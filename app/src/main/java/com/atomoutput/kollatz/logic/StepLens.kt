package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.InternalPart
import com.atomoutput.kollatz.data.MotionLock
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepCondition
import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.data.VoiceTargets
import com.atomoutput.kollatz.data.internalChannelForTrack
import com.atomoutput.kollatz.data.sourceHeard
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * What the sequencer grid is showing, and what a stroke across a row writes.
 *
 * The step editor edits one step at a time, which is the wrong grain for most of what a
 * pattern's feel is made of: an accent contour, a bar that gets less certain towards its end,
 * a hat line that drags. A lens turns the whole row into one parameter, so that shape is one
 * stroke rather than sixteen trips through an editor.
 */
enum class GridLens(val label: String) {
    TRIG("Trig"),
    VELOCITY("Velocity"),
    CHANCE("Chance"),
    TIMING("Timing"),
    RETRIG("Retrig"),
    CONDITION("Condition"),
    LOCK("Lock");

    /** Whether a drag across the row draws values, rather than painting steps on and off. */
    val draws: Boolean get() = this != TRIG && this != CONDITION
}

/** The parameter the [GridLens.LOCK] lens writes as a per-step lock. */
sealed interface LockTarget {
    val label: String

    /** Which target this is, whatever it is called today: what the ring remembers choosing. */
    val key: String

    /** One of the track's CC sliders, locked through [MotionLock.genericCCOverrides]. */
    data class GenericCC(val sliderId: Int, override val label: String) : LockTarget {
        override val key: String get() = "cc.$sliderId"
    }

    /**
     * One of the internal voice's settings, locked through [MotionLock.voiceOverrides] exactly as
     * the step page's voice locks are. [base] is the part's own value on the same 0..127 scale,
     * which is what a step without the lock plays.
     */
    data class Voice(val param: Int, override val label: String, val base: Int) : LockTarget {
        override val key: String get() = "voice.$param"
    }
}

object StepLens {

    /**
     * The conditions a tap steps through in [GridLens.CONDITION], most useful first.
     *
     * Not all fifteen: a lens is for shaping quickly, and the full set with its descriptions
     * stays one tap away in the inspector.
     */
    val conditionCycle: List<StepCondition> = listOf(
        StepCondition.ALWAYS,
        StepCondition.PLAY_1_OF_2,
        StepCondition.EVERY_2,
        StepCondition.PLAY_1_OF_4,
        StepCondition.PLAY_3_OF_4,
        StepCondition.FILL,
        StepCondition.NOT_FILL,
        StepCondition.PERCENT_50
    )

    fun nextCondition(current: StepCondition): StepCondition {
        val i = conditionCycle.indexOf(current)
        return conditionCycle[(i + 1).mod(conditionCycle.size)]
    }

    /** Micro-timing within this distance of zero snaps to the grid, so "straight" is reachable by hand. */
    const val TIMING_DEAD_ZONE = 4

    /**
     * How tall the lens draws [step], as a fraction of the row.
     *
     * [GridLens.TIMING] is bipolar: positive is early (drawn above the centre line), negative
     * is late. Null when the lens has nothing to draw — an inactive step, or a lens that shows
     * a label rather than a height.
     */
    fun value(lens: GridLens, step: SequencerStep, track: Track, lock: LockTarget?): Float? {
        if (!step.isActive) return null
        return when (lens) {
            GridLens.TRIG, GridLens.CONDITION -> null
            GridLens.VELOCITY -> step.velocity / 127f
            GridLens.CHANCE -> step.probability
            GridLens.TIMING -> -step.microTiming / 50f
            GridLens.RETRIG -> step.retrigCount / 8f
            GridLens.LOCK -> lock?.let { lockValue(step, it) ?: baseValue(track, it) }?.let { it / 127f }
        }
    }

    /** Whether [step] carries its own value for [target], rather than inheriting the track's. */
    fun isLocked(step: SequencerStep, target: LockTarget): Boolean =
        lockValue(step, target) != null

    /**
     * [step] with [lens] set from [fraction] of the row's height (0 at the floor, 1 at the top).
     *
     * An inactive step is returned unchanged: a lens shapes the notes that exist, and turning
     * steps on belongs to [GridLens.TRIG], where it is visible that that is what is happening.
     */
    fun apply(
        lens: GridLens,
        step: SequencerStep,
        fraction: Float,
        track: Track,
        lock: LockTarget? = null,
        condition: StepCondition? = null
    ): SequencerStep {
        if (!step.isActive) return step
        val f = fraction.coerceIn(0f, 1f)
        return when (lens) {
            GridLens.TRIG -> step
            GridLens.VELOCITY -> {
                step.withVelocity((1 + (f * 126).roundToInt()).coerceIn(1, 127))
            }
            GridLens.CHANCE -> step.copy(probability = (f * 20).roundToInt() / 20f)
            GridLens.TIMING -> {
                val m = ((0.5f - f) * 100).roundToInt()
                step.copy(microTiming = if (abs(m) < TIMING_DEAD_ZONE) 0 else m.coerceIn(-50, 50))
            }
            GridLens.RETRIG -> step.copy(retrigCount = ceil(f * 8).toInt().coerceIn(1, 8))
            GridLens.CONDITION -> if (condition != null) step.copy(condition = condition) else step
            GridLens.LOCK -> if (lock == null) step else withLock(step, track, lock, (f * 127).roundToInt())
        }
    }

    /** Remove only the selected layer, preserving notes and unrelated automation. */
    fun clear(lens: GridLens, step: SequencerStep, track: Track, target: LockTarget?): SequencerStep = when (lens) {
        GridLens.CHANCE -> step.copy(probability = 1f)
        GridLens.TIMING -> step.copy(microTiming = 0)
        GridLens.RETRIG -> step.copy(retrigCount = 1)
        GridLens.CONDITION -> step.copy(condition = StepCondition.ALWAYS)
        GridLens.LOCK -> {
            val old = step.motionLock
            if (old == null || target == null) step else {
                val lock = when (target) {
                    is LockTarget.GenericCC -> old.copy(genericCCOverrides = old.genericCCOverrides?.minus(target.sliderId)?.takeIf { it.isNotEmpty() })
                    is LockTarget.Voice -> old.copy(voiceOverrides = old.voiceOverrides?.minus(target.param)?.takeIf { it.isNotEmpty() })
                }
                step.copy(motionLock = lock.takeUnless { it == MotionLock() })
            }
        }
        else -> step
    }

    /** The value [step] shows under [lens], written the way the status line says it. */
    fun describe(lens: GridLens, step: SequencerStep, track: Track, lock: LockTarget?): String {
        if (!step.isActive) return "off"
        return when (lens) {
            GridLens.TRIG -> "on"
            GridLens.VELOCITY -> step.velocity.toString()
            GridLens.CHANCE -> "${(step.probability * 100).roundToInt()}%"
            GridLens.TIMING -> when {
                step.microTiming == 0 -> "on the grid"
                step.microTiming < 0 -> "early ${-step.microTiming}"
                else -> "late ${step.microTiming}"
            }
            GridLens.RETRIG -> "${step.retrigCount}×"
            GridLens.CONDITION ->
                if (step.condition == StepCondition.ALWAYS) "always"
                else "${step.condition.label} — ${step.condition.description.removeSuffix(".")}"
            GridLens.LOCK -> when {
                lock == null -> "no target"
                else -> lockValue(step, lock)?.toString() ?: "track value ${baseValue(track, lock)}"
            }
        }
    }

    // ---------------------------------------------------------------------------------------

    private fun lockValue(step: SequencerStep, target: LockTarget): Int? {
        val lock = step.motionLock ?: return null
        return when (target) {
            is LockTarget.GenericCC -> lock.genericCCOverrides?.get(target.sliderId)
            is LockTarget.Voice -> lock.voiceOverrides?.get(target.param)
        }
    }

    private fun baseValue(track: Track, target: LockTarget): Int = when (target) {
        is LockTarget.GenericCC ->
            track.genericConfig.ccSliders.firstOrNull { it.id == target.sliderId }?.value ?: 64
        is LockTarget.Voice -> target.base
    }

    private fun withLock(step: SequencerStep, track: Track, target: LockTarget, raw: Int): SequencerStep {
        val value = raw.coerceIn(0, 127)
        val lock = step.motionLock ?: MotionLock()
        val updated = when (target) {
            is LockTarget.GenericCC -> lock.copy(
                genericCCOverrides = (lock.genericCCOverrides ?: emptyMap()) + (target.sliderId to value)
            )
            is LockTarget.Voice -> lock.copy(
                voiceOverrides = (lock.voiceOverrides ?: emptyMap()) + (target.param to value)
            )
        }
        return step.copy(motionLock = updated)
    }

    /**
     * The lock targets a track offers, in the order the ring steps through them: its CC sliders,
     * then, when [voice] is the part the track plays (null when the rig does not send the track to
     * the internal voice), whatever of the voice [VoiceTargets.offered] says would be heard.
     * [sourceHeard] is `GlitchPatch.sourceHeard` for the track's channel.
     */
    fun lockTargets(track: Track, voice: InternalPart? = null, sourceHeard: Boolean = true): List<LockTarget> =
        track.genericConfig.ccSliders.map { LockTarget.GenericCC(it.id, it.label) } +
            (voice?.let { part ->
                VoiceTargets.offered(part, sourceHeard).mapNotNull { param ->
                    val label = VoiceTargets.label(part, param) ?: return@mapNotNull null
                    LockTarget.Voice(param, label, VoiceTargets.control127(part, param) ?: 64)
                }
            } ?: emptyList())

    /**
     * [lockTargets] for track [trackIdx] of [patch]: the voice's too when [playsVoice], which is the
     * rig's to say (its channel reaches the internal voice), not the patch's.
     */
    fun lockTargets(patch: GlitchPatch, trackIdx: Int, playsVoice: Boolean): List<LockTarget> {
        val track = patch.tracks.getOrNull(trackIdx) ?: return emptyList()
        if (!playsVoice) return lockTargets(track)
        val channel = internalChannelForTrack(trackIdx, patch.tracks)
        return lockTargets(track, patch.internalParts.forChannel(channel), patch.sourceHeard(channel))
    }

    /** The target the ring draws: the one chosen by [key] if the track still offers it, else the first. */
    fun chosen(targets: List<LockTarget>, key: String?): LockTarget? =
        targets.firstOrNull { it.key == key } ?: targets.firstOrNull()
}
