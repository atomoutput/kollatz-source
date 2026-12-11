package com.atomoutput.kollatz.engine

import com.atomoutput.kollatz.data.EngineParam
import com.atomoutput.kollatz.data.InternalParts
import java.util.concurrent.atomic.AtomicIntegerArray

/**
 * Where modulation lanes and LFOs are holding the internal voice's settings, per channel
 * (docs/voice-automation.md).
 *
 * A lane or an LFO sends a setting when its value moves. Anything that sends the whole part again
 * would undo it until the next move: a step's voice lock being put back, an edit on the sound page,
 * a preset. So what they hold is kept here, and whoever publishes a part applies it on top
 * ([forEachHeld]). A step's own lock still wins on its step, because the trigger applies its locks
 * after the part.
 *
 * Holding lapses. Each tick the sequencer says what is still being driven ([hold], [keep]); a setting
 * nothing drove that tick is let go, and its channel named to [endTick] so the part can be sent again
 * without it. That is how removing, muting or retargeting a lane or an LFO puts the part back.
 *
 * Values are written on the tick thread and read wherever a part is published, so they are atomic;
 * [seen] is the tick thread's alone. Nothing allocates per tick.
 */
class VoiceModulation {

    private val size = InternalParts.CHANNELS * EngineParam.COUNT
    private val values = AtomicIntegerArray(size).also { for (i in 0 until size) it.set(i, NONE) }
    private val seen = BooleanArray(size)

    private fun at(channel: Int, param: Int): Int = (channel and 0x0F) * EngineParam.COUNT + param

    /** A new tick: nothing is driven until said otherwise. */
    fun beginTick() {
        seen.fill(false)
    }

    /** [channel]'s [param] is held at [value] (0..127) from now. */
    fun hold(channel: Int, param: Int, value: Int) {
        if (param !in 0 until EngineParam.COUNT) return
        val i = at(channel, param)
        values.set(i, value.coerceIn(0, 127))
        seen[i] = true
    }

    /** [channel]'s [param] is still driven, though nothing new was sent this tick. */
    fun keep(channel: Int, param: Int) {
        if (param !in 0 until EngineParam.COUNT) return
        seen[at(channel, param)] = true
    }

    /**
     * The tick is over: let go of whatever nothing drove, and hand each channel that lost a setting
     * to [released] once, so its part can be published without it.
     */
    fun endTick(released: (Int) -> Unit) {
        var channels = 0
        for (i in 0 until size) {
            if (!seen[i] && values.get(i) != NONE) {
                values.set(i, NONE)
                channels = channels or (1 shl (i / EngineParam.COUNT))
            }
        }
        if (channels == 0) return
        for (ch in 0 until InternalParts.CHANNELS) if (channels and (1 shl ch) != 0) released(ch)
    }

    /** Each setting held on [channel], as (engine parameter, 0..127). Safe from any thread. */
    inline fun forEachHeld(channel: Int, action: (Int, Int) -> Unit) {
        for (param in 0 until EngineParam.COUNT) {
            val v = valueAt(channel, param)
            if (v != NONE) action(param, v)
        }
    }

    /** What [channel]'s [param] is held at, or [NONE]. */
    fun valueAt(channel: Int, param: Int): Int =
        if (param !in 0 until EngineParam.COUNT) NONE else values.get(at(channel, param))

    /** Let go of everything; true if anything was held, so the caller knows to publish the parts. */
    fun clear(): Boolean {
        var any = false
        for (i in 0 until size) if (values.getAndSet(i, NONE) != NONE) any = true
        return any
    }

    companion object {
        const val NONE = -1
    }
}
