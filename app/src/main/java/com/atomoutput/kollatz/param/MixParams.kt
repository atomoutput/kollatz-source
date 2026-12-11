package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.EchoSettings
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.InternalParts
import com.atomoutput.kollatz.data.SpaceSettings
import kotlin.math.roundToInt

/**
 * The internal engine's output stage: the two effects every part sends to, their returns, and the
 * master level (docs/effects.md). Mix mode's banks. Plain edits of the project, which the engine
 * follows.
 */
object MixParams {

    private val SPACE = SpaceSettings()
    private val ECHO = EchoSettings()

    private fun percent(default: Float) = Domain.Continuous(0f, 1f, default, shown = 100f)

    private fun space(
        key: String, name: String, domain: Domain, unit: String = "",
        read: (SpaceSettings) -> Float, write: (SpaceSettings, Float) -> SpaceSettings
    ) = patchParam("mix.space.$key", name, domain, unit,
        read = { read(it.internalParts.space) },
        write = { p, v -> p.copy(internalParts = p.internalParts.withSpace(write(p.internalParts.space, v))) })

    private fun echo(
        key: String, name: String, domain: Domain, unit: String = "",
        read: (EchoSettings) -> Float, write: (EchoSettings, Float) -> EchoSettings
    ) = patchParam("mix.echo.$key", name, domain, unit,
        read = { read(it.internalParts.echo) },
        write = { p, v -> p.copy(internalParts = p.internalParts.withEcho(write(p.internalParts.echo, v))) })

    // ---- the space -----------------------------------------------------------------------------

    val DECAY = space("decay", "decay",
        Domain.Log(SpaceSettings.MIN_DECAY_SECONDS, SpaceSettings.MAX_DECAY_SECONDS, SPACE.decaySeconds), "s",
        read = { it.decaySeconds }, write = { s, v -> s.copy(decaySeconds = v) })

    val SIZE = space("size", "size", Domain.Log(SpaceSettings.MIN_SIZE, SpaceSettings.MAX_SIZE, SPACE.size), "×",
        read = { it.size }, write = { s, v -> s.copy(size = v) })

    val PREDELAY = space("predelay", "pre-delay", Domain.Continuous(0f, SpaceSettings.MAX_PREDELAY_MS, SPACE.predelayMs), "ms",
        read = { it.predelayMs }, write = { s, v -> s.copy(predelayMs = v) })

    val DAMPING = space("damping", "damping", percent(SPACE.damping), "%",
        read = { it.damping }, write = { s, v -> s.copy(damping = v) })

    val SPACE_LOW_CUT = space("lowCut", "low cut",
        Domain.Log(SpaceSettings.MIN_LOW_CUT_HZ, SpaceSettings.MAX_LOW_CUT_HZ, SPACE.lowCutHz), "Hz",
        read = { it.lowCutHz }, write = { s, v -> s.copy(lowCutHz = v) })

    val DIFFUSION = space("diffusion", "diffusion", percent(SPACE.diffusion), "%",
        read = { it.diffusion }, write = { s, v -> s.copy(diffusion = v) })

    val WIDTH = space("width", "width", percent(SPACE.width), "%",
        read = { it.width }, write = { s, v -> s.copy(width = v) })

    val SPACE_FREEZE = space("freeze", "freeze", onOff(), read = { if (it.freeze) 1f else 0f },
        write = { s, v -> s.copy(freeze = v >= 0.5f) })

    val SHIMMER = space("shimmer", "shimmer", percent(SPACE.shimmer), "%",
        read = { it.shimmer }, write = { s, v -> s.copy(shimmer = v) })

    val INTERVAL = space("interval", "interval",
        Domain.Choice(SpaceSettings.INTERVALS.map { if (it > 0) "+$it" else "$it" }, SPACE.interval),
        read = { it.interval.toFloat() }, write = { s, v -> s.copy(interval = v.roundToInt()) })

    val MOTION = space("motion", "motion", percent(SPACE.motion), "%",
        read = { it.motion }, write = { s, v -> s.copy(motion = v) })

    val SPACE_DUCK = space("duck", "duck", percent(SPACE.duck), "%",
        read = { it.duck }, write = { s, v -> s.copy(duck = v) })

    val RETURN = space("return", "space return",
        Domain.Continuous(SpaceSettings.MIN_RETURN_DB, SpaceSettings.MAX_RETURN_DB, SPACE.returnDb, decimals = 1), "dB",
        read = { it.returnDb }, write = { s, v -> s.copy(returnDb = v) })

    // ---- the echo ------------------------------------------------------------------------------

    private val DIVISIONS = Domain.Choice(EchoSettings.DIVISIONS.map { it.label }, ECHO.division)
    private val FREE_TIME = Domain.Log(EchoSettings.MIN_TIME_MS, EchoSettings.MAX_TIME_MS, ECHO.timeMs)

    /** The tempo a synced echo divides: the project's, at its speed, as the sequence is heard. */
    private fun GlitchPatch.heardBpm(): Float = bpm * speedMultiplier

    /**
     * The echo's time: a division of the beat while synced, milliseconds while free. One cell, whose
     * domain and unit follow [SYNC], so the bank never shows a time that is not the one in force.
     */
    val TIME = ParamSpec(
        ParamId("mix.echo.time"), "time", ParamScope.PATCH, DIVISIONS,
        domainOf = { p, _ -> if (p.internalParts.echo.sync) DIVISIONS else FREE_TIME },
        unitOf = { p, _ -> if (p.internalParts.echo.sync) "" else "ms" },
        read = { p, _ -> p.internalParts.echo.let { if (it.sync) it.division.toFloat() else it.timeMs } },
        write = { p, _, v ->
            val e = p.internalParts.echo
            val next = if (e.sync) e.copy(division = v.roundToInt()) else e.copy(timeMs = v)
            p.copy(internalParts = p.internalParts.withEcho(next)).sameIfEqual(p)
        }
    )

    /**
     * Whether the time follows the tempo. Switching carries the time across — a free time becomes
     * its nearest division, a division becomes its milliseconds at this tempo — so the echo does not
     * jump when the switch is thrown.
     */
    val SYNC = patchParam("mix.echo.sync", "sync", Domain.Choice(listOf("free", "sync"), if (ECHO.sync) 1 else 0),
        read = { if (it.internalParts.echo.sync) 1f else 0f },
        write = { p, v ->
            val e = p.internalParts.echo
            val sync = v >= 0.5f
            val next = when {
                sync == e.sync -> e
                sync -> e.copy(sync = true, division = EchoSettings.nearestDivision(e.timeMs / 1000f, p.heardBpm()))
                else -> e.copy(sync = false, timeMs = e.seconds(p.heardBpm()) * 1000f)
            }
            p.copy(internalParts = p.internalParts.withEcho(next))
        })

    val FEEDBACK = echo("feedback", "feedback", Domain.Continuous(0f, EchoSettings.MAX_FEEDBACK, ECHO.feedback, shown = 100f), "%",
        read = { it.feedback }, write = { e, v -> e.copy(feedback = v) })

    val MODE = echo("mode", "mode", Domain.Choice(EchoSettings.MODES, ECHO.mode),
        read = { it.mode.toFloat() }, write = { e, v -> e.copy(mode = v.roundToInt()) })

    val HIGH_CUT = echo("highCut", "high cut", Domain.Log(EchoSettings.MIN_HIGH_CUT_HZ, EchoSettings.MAX_HIGH_CUT_HZ, ECHO.highCutHz), "Hz",
        read = { it.highCutHz }, write = { e, v -> e.copy(highCutHz = v) })

    val ECHO_LOW_CUT = echo("lowCut", "low cut", Domain.Log(EchoSettings.MIN_LOW_CUT_HZ, EchoSettings.MAX_LOW_CUT_HZ, ECHO.lowCutHz), "Hz",
        read = { it.lowCutHz }, write = { e, v -> e.copy(lowCutHz = v) })

    val DRIVE = echo("drive", "drive", percent(ECHO.drive), "%", read = { it.drive }, write = { e, v -> e.copy(drive = v) })

    val ECHO_FREEZE = echo("freeze", "freeze", onOff(), read = { if (it.freeze) 1f else 0f },
        write = { e, v -> e.copy(freeze = v >= 0.5f) })

    val SPREAD = echo("spread", "spread", Domain.Continuous(0f, 1f, ECHO.spread, shown = EchoSettings.MAX_SPREAD_MS), "ms",
        read = { it.spread }, write = { e, v -> e.copy(spread = v) })

    val WOW = echo("wow", "wow", percent(ECHO.wow), "%", read = { it.wow }, write = { e, v -> e.copy(wow = v) })

    val SMEAR = echo("smear", "smear", percent(ECHO.smear), "%", read = { it.smear }, write = { e, v -> e.copy(smear = v) })

    val ECHO_DUCK = echo("duck", "duck", percent(ECHO.duck), "%", read = { it.duck }, write = { e, v -> e.copy(duck = v) })

    val ECHO_RETURN = echo("return", "echo return",
        Domain.Continuous(SpaceSettings.MIN_RETURN_DB, SpaceSettings.MAX_RETURN_DB, ECHO.returnDb, decimals = 1), "dB",
        read = { it.returnDb }, write = { e, v -> e.copy(returnDb = v) })

    val TO_SPACE = echo("toSpace", "echo to space", percent(ECHO.toSpace), "%",
        read = { it.toSpace }, write = { e, v -> e.copy(toSpace = v) })

    // ---- the instrument ------------------------------------------------------------------------

    val MASTER = patchParam("mix.master", "master",
        Domain.Continuous(InternalParts.MIN_OUTPUT_DB, InternalParts.MAX_OUTPUT_DB, InternalParts.DEFAULT_OUTPUT_DB, decimals = 1), "dB",
        read = { it.internalParts.outputDb },
        write = { p, v -> p.copy(internalParts = p.internalParts.withOutputDb(v)) })

    val SPACE_ALL: List<ParamSpec> = listOf(
        DECAY, SIZE, PREDELAY, DAMPING, SPACE_LOW_CUT, DIFFUSION, WIDTH, SPACE_FREEZE, SHIMMER, INTERVAL, MOTION, SPACE_DUCK, RETURN
    )

    val ECHO_ALL: List<ParamSpec> = listOf(
        TIME, SYNC, FEEDBACK, MODE, HIGH_CUT, ECHO_LOW_CUT, DRIVE, ECHO_FREEZE, SPREAD, WOW, SMEAR, ECHO_DUCK, ECHO_RETURN, TO_SPACE
    )

    val all: List<ParamSpec> = SPACE_ALL + ECHO_ALL + MASTER
}
