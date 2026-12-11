package com.atomoutput.kollatz.acid

/**
 * Rhythmic motifs for acid pattern generation.
 */
enum class MotifStep { HIT, REST }

data class AcidMotif(
    val name: String,
    val pattern: List<MotifStep>,
    val gateRange: IntRange,
    val description: String
)

object AcidMotifs {

    val ALL: List<AcidMotif> = listOf(
        AcidMotif(
            name = "Four on Floor",
            pattern = listOf(MotifStep.HIT, MotifStep.HIT, MotifStep.HIT, MotifStep.HIT),
            gateRange = 70..90,
            description = "Classic 4/4 kick pattern"
        ),
        AcidMotif(
            name = "Offbeat",
            pattern = listOf(MotifStep.REST, MotifStep.HIT, MotifStep.REST, MotifStep.HIT),
            gateRange = 50..70,
            description = "Upbeat emphasis"
        ),
        AcidMotif(
            name = "Syncopated",
            pattern = listOf(MotifStep.HIT, MotifStep.REST, MotifStep.HIT, MotifStep.REST),
            gateRange = 40..60,
            description = "Downbeat emphasis with gaps"
        ),
        AcidMotif(
            name = "Acid Bounce",
            pattern = listOf(MotifStep.HIT, MotifStep.HIT, MotifStep.REST, MotifStep.HIT),
            gateRange = 60..80,
            description = "Classic acid house bounce"
        ),
        AcidMotif(
            name = "Tresillo",
            pattern = listOf(
                MotifStep.HIT, MotifStep.REST, MotifStep.REST, MotifStep.HIT,
                MotifStep.REST, MotifStep.REST, MotifStep.HIT, MotifStep.REST
            ),
            gateRange = 50..70,
            description = "3-3-2 Latin rhythm"
        ),
        AcidMotif(
            name = "Habanera",
            pattern = listOf(
                MotifStep.HIT, MotifStep.REST, MotifStep.HIT, MotifStep.HIT,
                MotifStep.REST, MotifStep.REST, MotifStep.HIT, MotifStep.REST
            ),
            gateRange = 60..80,
            description = "Classic Cuban rhythm"
        ),
        AcidMotif(
            name = "Sixteenth",
            pattern = List(8) { MotifStep.HIT },
            gateRange = 30..50,
            description = "Fast running sixteenths"
        ),
        AcidMotif(
            name = "Gallop",
            pattern = listOf(
                MotifStep.HIT, MotifStep.HIT, MotifStep.REST,
                MotifStep.HIT, MotifStep.HIT, MotifStep.REST
            ),
            gateRange = 50..70,
            description = "Galloping rhythm"
        ),
        AcidMotif(
            name = "Clave",
            pattern = listOf(
                MotifStep.HIT, MotifStep.REST, MotifStep.HIT, MotifStep.REST, MotifStep.REST,
                MotifStep.HIT, MotifStep.REST, MotifStep.HIT, MotifStep.REST
            ),
            gateRange = 50..70,
            description = "3-2 Son clave"
        ),
        AcidMotif(
            name = "Broken",
            pattern = listOf(
                MotifStep.HIT, MotifStep.REST, MotifStep.REST, MotifStep.HIT,
                MotifStep.HIT, MotifStep.REST, MotifStep.HIT, MotifStep.REST
            ),
            gateRange = 40..60,
            description = "Broken beat pattern"
        )
    )
}
