package com.atomoutput.kollatz.param

import androidx.compose.runtime.Immutable
import com.atomoutput.kollatz.data.GlitchPatch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A parameter's name in the app: the one key every control, the readout, the legend, TalkBack,
 * a hold action and an undo gesture agree on.
 *
 * Keys are dotted, scope first (`track.swing`, `step.chance`, `patch.bpm`), and follow
 * [com.atomoutput.kollatz.data.ModTarget]'s spelling where a parameter is also a modulation
 * target, so the two can meet without a translation table. Treat a key as stored data: it may
 * be written to project files once locks and XY assignments target parameters by key.
 */
@JvmInline
value class ParamId(val key: String) {
    override fun toString(): String = key
}

/** What a parameter belongs to, and so which parts of a [ParamAddress] it reads. */
enum class ParamScope {
    /** One value for the whole project; track and step are ignored. */
    PATCH,

    /** One value per track; step is ignored. */
    TRACK,

    /** One value per step of a track. */
    STEP,

    /** One value per playhead of a track: the address's index names the head. */
    HEAD,

    /** One value per modulation lane of a track: the address's index is the lane's place in the list. */
    LANE,

    /** One value per trigger lane of a track: the index is the lane's kind, a [com.atomoutput.kollatz.data.TriggerLaneType] ordinal. */
    TRIG,

    /** Not the project's at all but the session's, such as what breeding mutates; never saved, never undone. */
    SESSION,

    /** One value per MIDI channel's internal voice: the address's index is the channel. */
    CHANNEL,

    /** One value per LFO of a track: the index is the LFO's place. */
    LFO,

    /** One value per conditional rule of the project: the index is the rule's place in the list. */
    RULE,

    /** One value per note: the address's step is the note's step and its index the note's pitch. */
    NOTE,

    /** One value per XY pad CC mapping: the index is the mapping's place in the list. */
    MAPPING,

    /** One value per CC slider of a track: the index is the slider's place in the track's list. */
    SLIDER
}

/**
 * One value: a parameter, and the track, step and index it is read on where its scope needs
 * them. The index names a playhead for a [ParamScope.HEAD] parameter, a lane for a [ParamScope.LANE] one,
 * a pitch for a [ParamScope.NOTE] one.
 */
@Immutable
data class ParamAddress(val id: ParamId, val track: Int = 0, val step: Int = 0, val index: Int = 0)

/**
 * The values a parameter can take, as a [Float] in the parameter's own units, and how each is
 * written.
 *
 * Everything is a float so one control can drag any parameter: a whole number is its own
 * value, a choice is its index. [snap] is applied before every write, so a drag can pass any
 * position and the model only ever sees a legal value.
 */
@Immutable
sealed interface Domain {
    val min: Float
    val max: Float
    val default: Float

    /** The nearest legal value to [value]. */
    fun snap(value: Float): Float

    /** [value] as text: exact, and zero-padded where the look asks for it. Never the unit. */
    fun format(value: Float): String

    /** Where [value] sits between [min] and [max], from 0 to 1: what a picture of it draws. */
    fun normalize(value: Float): Float =
        if (max == min) 0f else ((snap(value) - min) / (max - min)).coerceIn(0f, 1f)

    /** The legal value at [fraction] of the way from [min] to [max]. */
    fun denormalize(fraction: Float): Float = snap(min + fraction.coerceIn(0f, 1f) * (max - min))

    /**
     * Whole numbers from [first] to [last].
     *
     * @param signed draw a sign on every value, zero included (`+00`): for a parameter whose
     *   centre is zero, so the sign is part of reading it.
     * @param digits the width numbers are zero-padded to.
     * @param offLabel what [first] reads as when it means "none" rather than a number: a lock
     *   that is not set reads "—".
     * @param per shown divided by this, to two places: a length counted in quarter steps reads
     *   in steps (`1.25`). One shows the number itself.
     */
    data class Whole(
        val first: Int,
        val last: Int,
        val initial: Int,
        val signed: Boolean = false,
        val digits: Int = 2,
        val offLabel: String? = null,
        val per: Int = 1
    ) : Domain {
        init {
            require(first <= last) { "empty range $first..$last" }
            require(initial in first..last) { "default $initial outside $first..$last" }
        }

        override val min: Float get() = first.toFloat()
        override val max: Float get() = last.toFloat()
        override val default: Float get() = initial.toFloat()

        override fun snap(value: Float): Float =
            if (value.isNaN()) default else value.roundToInt().coerceIn(first, last).toFloat()

        override fun format(value: Float): String {
            val v = snap(value).toInt()
            if (offLabel != null && v == first) return offLabel
            if (per > 1) return String.format(java.util.Locale.ROOT, "%.2f", v.toFloat() / per)
            val digitsText = abs(v).toString().padStart(digits, '0')
            return when {
                v < 0 -> "-$digitsText"
                signed -> "+$digitsText"
                else -> digitsText
            }
        }
    }

    /**
     * A continuous range from [min] to [max], shown multiplied by [shown] to [decimals] places:
     * a chance stored from 0 to 1 reads as `75`.
     */
    data class Continuous(
        override val min: Float,
        override val max: Float,
        override val default: Float,
        val shown: Float = 1f,
        val decimals: Int = 0
    ) : Domain {
        init {
            require(min < max) { "empty range $min..$max" }
            require(default in min..max) { "default $default outside $min..$max" }
        }

        override fun snap(value: Float): Float = if (value.isNaN()) default else value.coerceIn(min, max)

        /** Zero-padded to two figures when whole, as every other number in the frame is. */
        override fun format(value: Float): String {
            val text = String.format(java.util.Locale.ROOT, "%.${decimals}f", snap(value) * shown)
            return if (decimals == 0) text.padStart(2, '0') else text
        }
    }

    /**
     * A range read on a log scale, for a quantity that spans decades: a rate from 0.01 Hz to
     * 96 kHz, a length from five milliseconds to twenty seconds. A drag moves it by ratios, so every
     * decade gets the same throw. Shown to three significant figures.
     */
    data class Log(
        override val min: Float,
        override val max: Float,
        override val default: Float
    ) : Domain {
        init {
            require(min > 0f && min < max) { "a log range needs 0 < min < max, not $min..$max" }
            require(default in min..max) { "default $default outside $min..$max" }
        }

        override fun snap(value: Float): Float = if (value.isNaN()) default else value.coerceIn(min, max)

        override fun normalize(value: Float): Float =
            (kotlin.math.ln(snap(value) / min) / kotlin.math.ln(max / min)).coerceIn(0f, 1f)

        override fun denormalize(fraction: Float): Float =
            snap(min * kotlin.math.exp(fraction.coerceIn(0f, 1f) * kotlin.math.ln(max / min)))

        override fun format(value: Float): String {
            val v = snap(value)
            val decimals = when {
                v >= 100f -> 0
                v >= 10f -> 1
                v >= 1f -> 2
                else -> 3
            }
            return String.format(java.util.Locale.ROOT, "%.${decimals}f", v)
        }
    }

    /**
     * One of [options], by index. The words are lowercase, as the look writes them, and an
     * option the model spells as a number (`1/16`, `3:4`) keeps that spelling.
     */
    data class Choice(val options: List<String>, val initial: Int = 0) : Domain {
        init {
            require(options.isNotEmpty()) { "a choice needs options" }
            require(initial in options.indices) { "default $initial outside ${options.indices}" }
        }

        override val min: Float get() = 0f
        override val max: Float get() = (options.size - 1).toFloat()
        override val default: Float get() = initial.toFloat()

        override fun snap(value: Float): Float =
            if (value.isNaN()) default else value.roundToInt().coerceIn(0, options.size - 1).toFloat()

        override fun format(value: Float): String = options[snap(value).toInt()]
    }
}

/**
 * Everything the interface needs to know about one parameter, in one place.
 *
 * [read] and [write] are pure: they take a project and give a value or a new project, so the
 * whole catalogue is tested without a view model, and the view model's one write path
 * ([com.atomoutput.kollatz.viewmodel.SequencerViewModel.setParam]) wraps every one of them in
 * the same undo gesture. A write receives a value already passed through [Domain.snap], and
 * returns the same instance when nothing changes, so an edit that changes nothing records
 * nothing.
 *
 * Deliberately absent: how the parameter is drawn. Pictures belong to the interface and are
 * looked up there by [id]; this layer has no idea what a glyph is.
 *
 * @param name what the readout, the legend and TalkBack call it: lowercase words, unique on
 *   any one page so nothing in view shares a name (a head's "rate" and the loop's never meet).
 * @param unit what follows the number in the readout (`%`, `bpm`), or empty.
 * @param command true when the change is more than an edit of the project, such as the pattern
 *   source, which switches several generators as one undo step. Its [set] changes nothing, and
 *   the view model carries the change out by [id].
 */
@Immutable
class ParamSpec(
    val id: ParamId,
    val name: String,
    val scope: ParamScope,
    val domain: Domain,
    val unit: String = "",
    val command: Boolean = false,
    private val labelOf: ((GlitchPatch, ParamAddress) -> String?)? = null,
    private val domainOf: ((GlitchPatch, ParamAddress) -> Domain?)? = null,
    private val unitOf: ((GlitchPatch, ParamAddress) -> String?)? = null,
    private val read: (patch: GlitchPatch, at: ParamAddress) -> Float?,
    private val write: (patch: GlitchPatch, at: ParamAddress, value: Float) -> GlitchPatch
) {
    /**
     * What this parameter is called at [address]: its [name], unless it is one of a family whose
     * members are named by the track (lock 3 is "fold" on one track and "cutoff" on another).
     */
    fun label(patch: GlitchPatch, address: ParamAddress): String = labelOf?.invoke(patch, address) ?: name

    /**
     * The values this parameter can take at [address]: its [domain], unless the choices belong to
     * the track (a lane's targets are a Volca part's parameters or a generic track's sliders).
     */
    fun domainAt(patch: GlitchPatch, address: ParamAddress): Domain = domainOf?.invoke(patch, address) ?: domain

    /** What follows the number at [address]: [unit], unless the domain changed underneath it (the echo's time is ms when free, a division when synced). */
    fun unitAt(patch: GlitchPatch, address: ParamAddress): String = unitOf?.invoke(patch, address) ?: unit

    /** Whether the address names something that exists: a lock family has as many as the track has targets. */
    fun present(patch: GlitchPatch, address: ParamAddress): Boolean = read(patch, address) != null

    /** The value at [address], or the default where the address names no track or step. */
    fun get(patch: GlitchPatch, address: ParamAddress): Float =
        domainAt(patch, address).let { d -> read(patch, address)?.let(d::snap) ?: d.default }

    /** [patch] with the value at [address] set to [value], snapped to a legal one. */
    fun set(patch: GlitchPatch, address: ParamAddress, value: Float): GlitchPatch =
        write(patch, address, domainAt(patch, address).snap(value))

    /** The value at [address] as text, for a cell. */
    fun format(patch: GlitchPatch, address: ParamAddress): String = domainAt(patch, address).format(get(patch, address))

    /**
     * Name, value and unit in words: the readout row, and what TalkBack says. [value] for one the
     * project does not hold: a session parameter's, which the view model keeps (see
     * `SequencerViewModel.sessionParamValues`), and which read from the project is only its default.
     */
    fun describe(patch: GlitchPatch, address: ParamAddress, value: Float? = null): String {
        val shown = value?.let { domainAt(patch, address).format(it) } ?: format(patch, address)
        return listOf(label(patch, address), shown, unitAt(patch, address)).filter { it.isNotEmpty() }.joinToString(" ")
    }

    override fun toString(): String = "ParamSpec($id)"
}
