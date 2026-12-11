package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.logic.MutationTarget

/**
 * Changing the pattern by selection and by chance: the pattern › vary page.
 *
 * Breeding's settings are the session's, not the project's (see the view model's
 * `BreedSettings`), so they are session parameters the view model reads and writes. Evolving
 * and the roll amounts are the track's.
 */
object VaryParams {

    val SCOPE = sessionParam("session.breed.scope", "breeds", Domain.Choice(listOf("this track", "all tracks")))

    val STRENGTH = sessionParam("session.breed.strength", "strength", Domain.Whole(1, 100, 30), "%")

    /** One switch per thing breeding may change, in the order the breeder lists them. */
    val MUTATES: List<ParamSpec> = MutationTarget.entries.map { t ->
        val initial = if (t == MutationTarget.TRIGGERS || t == MutationTarget.VELOCITY) 1 else 0
        sessionParam("session.breed.${t.name.lowercase()}", t.label.lowercase(), onOff(initial))
    }

    /** The track re-rolls itself every few bars. Turning it on turns the project-wide evolve off, as the toggle does. */
    val EVOLVE = projectTrackParam("track.evolve", "evolve", onOff(),
        read = { if (it.isGenerative) 1f else 0f },
        write = { p, t, v ->
            val on = v >= 1f
            val written = p.withTrack(t) { it.copy(isGenerative = on) }
            if (on && written !== p) written.copy(masterGenerative = false) else written
        })

    val EVERY = trackParam("track.evolve.bars", "every", Domain.Whole(1, 32, 4), unit = "bars",
        read = { it.generativeBars.toFloat() }, write = { t, v -> t.copy(generativeBars = v.toInt()) })

    val ROLL_DENSITY = trackParam("track.roll.density", "roll density", Domain.Whole(0, 100, 35), unit = "%",
        read = { it.density.toFloat() }, write = { t, v -> t.copy(density = v.toInt()) })

    val ROLL_INTENSITY = trackParam("track.roll.intensity", "roll intensity", Domain.Whole(0, 100, 100), unit = "%",
        read = { it.randIntensity.toFloat() }, write = { t, v -> t.copy(randIntensity = v.toInt()) })

    val session: List<ParamSpec> = listOf(SCOPE, STRENGTH) + MUTATES

    val all: List<ParamSpec> = session + listOf(EVOLVE, EVERY, ROLL_DENSITY, ROLL_INTENSITY)
}
