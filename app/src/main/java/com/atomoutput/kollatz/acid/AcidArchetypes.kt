package com.atomoutput.kollatz.acid

/**
 * Classic TB-303 acid pattern archetypes.
 */
data class AcidArchetype(
    val name: String,
    val description: String,
    val notes: List<Int>,       // Scale degrees (0 = root)
    val octaves: List<Int>,     // Octave offsets per note
    val slides: List<Boolean>,  // Slide per note
    val accents: List<Boolean>, // Accent per note
    val gateLengths: List<Int>? = null,
    val length: Int
)

object AcidArchetypes {

    val ALL: List<AcidArchetype> = listOf(
        AcidArchetype(
            name = "Phuture",
            description = "The original acid pattern",
            notes = listOf(0, 1, 0, 3),
            octaves = listOf(0, 0, 1, 0),
            slides = listOf(false, false, true, false),
            accents = listOf(false, false, true, false),
            length = 8
        ),
        AcidArchetype(
            name = "Octave Bounce",
            description = "Root-octave-fifth bounce",
            notes = listOf(0, 0, 0, 4),
            octaves = listOf(0, 1, 0, 0),
            slides = listOf(true, true, false, false),
            accents = listOf(false, true, false, true),
            length = 8
        ),
        AcidArchetype(
            name = "Chromatic Descent",
            description = "Descending chromatic with slides",
            notes = listOf(0, 0, 0, 0, 0, 0),
            octaves = listOf(1, 1, 1, 1, 1, 0),
            slides = listOf(true, true, true, true, true, false),
            accents = listOf(true, false, false, false, false, false),
            length = 8
        ),
        AcidArchetype(
            name = "Fifth Oscillation",
            description = "Root and fifth oscillation",
            notes = listOf(0, 4, 0, 4),
            octaves = listOf(0, 0, 0, 0),
            slides = listOf(false, true, false, true),
            accents = listOf(true, false, true, false),
            length = 8
        ),
        AcidArchetype(
            name = "Minor Groove",
            description = "Minor pentatonic groove",
            notes = listOf(0, 2, 3, 4, 3, 2),
            octaves = listOf(0, 0, 0, 0, 0, 0),
            slides = listOf(false, false, true, false, true, false),
            accents = listOf(true, false, false, true, false, false),
            length = 8
        ),
        AcidArchetype(
            name = "Acid Squelch",
            description = "High tension with slides",
            notes = listOf(0, 1, 2, 1, 0, 6),
            octaves = listOf(0, 0, 0, 0, 0, 0),
            slides = listOf(true, true, true, true, false, true),
            accents = listOf(false, true, false, true, false, true),
            length = 8
        ),
        AcidArchetype(
            name = "Bass Anchor",
            description = "Root-heavy with movement",
            notes = listOf(0, 0, 0, 4, 0, 0, 5, 4),
            octaves = listOf(0, 0, 0, 0, 0, 0, 0, 0),
            slides = listOf(false, false, false, true, false, false, true, false),
            accents = listOf(true, false, false, false, true, false, false, false),
            length = 8
        ),
        AcidArchetype(
            name = "Running",
            description = "Fast running sixteenth pattern",
            notes = listOf(0, 2, 3, 5, 3, 2, 0, 6),
            octaves = listOf(0, 0, 0, 0, 0, 0, 0, 0),
            slides = listOf(false, false, true, false, true, false, false, true),
            accents = listOf(true, false, false, false, false, false, false, false),
            length = 16
        )
    )
}
