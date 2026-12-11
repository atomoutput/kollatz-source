package com.atomoutput.kollatz.acid

/**
 * Musical scales for acid pattern generation.
 * Each entry is a pair of (display name, semitone intervals from root).
 */
object AcidScales {

    val ALL: List<Pair<String, List<Int>>> = listOf(
        // Common electronic music scales
        "Phrygian" to listOf(0, 1, 3, 5, 7, 8, 10),
        "Dorian" to listOf(0, 2, 3, 5, 7, 9, 10),
        "Aeolian" to listOf(0, 2, 3, 5, 7, 8, 10),
        "Minor" to listOf(0, 2, 3, 5, 7, 8, 10),
        "Major" to listOf(0, 2, 4, 5, 7, 9, 11),
        "Mixolydian" to listOf(0, 2, 4, 5, 7, 9, 10),
        "Lydian" to listOf(0, 2, 4, 6, 7, 9, 11),
        // Exotic/tension
        "Locrian" to listOf(0, 1, 3, 5, 6, 8, 10),
        "Harmonic Minor" to listOf(0, 2, 3, 5, 7, 8, 11),
        "Harmonic Major" to listOf(0, 2, 4, 5, 7, 8, 11),
        "Melodic Minor" to listOf(0, 2, 3, 5, 7, 9, 11),
        "Phrygian Dominant" to listOf(0, 1, 4, 5, 7, 8, 10),
        "Lydian Dominant" to listOf(0, 2, 4, 6, 7, 9, 10),
        "Super Locrian" to listOf(0, 1, 3, 4, 6, 8, 10),
        // World scales
        "Hungarian Minor" to listOf(0, 2, 3, 6, 7, 8, 11),
        "Spanish" to listOf(0, 1, 4, 5, 7, 9, 10),
        "Bhairav" to listOf(0, 1, 4, 5, 7, 8, 11),
        "Arabic" to listOf(0, 1, 4, 5, 7, 8, 11),
        "Neapolitan" to listOf(0, 1, 3, 5, 7, 9, 11),
        // Pentatonic/blues
        "Minor Pentatonic" to listOf(0, 3, 5, 7, 10),
        "Blues" to listOf(0, 3, 5, 6, 7, 10),
        // Symmetric
        "Diminished" to listOf(0, 2, 3, 5, 6, 8, 9, 11),
        "Enigmatic" to listOf(0, 1, 4, 6, 8, 10, 11),
        // Minimal
        "Darkness" to listOf(0, 1, 3),
        "Darkness II" to listOf(0, 1),
        "Single" to listOf(3),
        "Chromatic" to listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)
    )

    fun getScale(index: Int): List<Int> = ALL.getOrElse(index) { ALL[0] }.second
    fun getName(index: Int): String = ALL.getOrElse(index) { ALL[0] }.first

    val NOTE_NAMES = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

    fun noteName(midiNote: Int): String {
        val noteNum = midiNote % 12
        val octave = (midiNote / 12) - 1
        return "${NOTE_NAMES[noteNum]}$octave"
    }

    fun rootNoteName(rootNote: Int): String = NOTE_NAMES.getOrElse(rootNote) { "C" }
}
