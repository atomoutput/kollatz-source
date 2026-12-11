package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.*
import kotlin.random.Random

data class LfoOutput(
    val trackIdx: Int,
    val lfoIdx: Int,
    val modulatedValue: Int,      // the value to send, 0-127
    val genericCCSliderId: Int?,  // the track's slider it moves, or
    val voiceParam: Int? = null   // the voice setting it moves (see VoiceTargets)
)

/**
 * Advances every LFO by one base tick and reports the CC values that changed.
 *
 * The two modes keep different time. A synced LFO is musical: its phase is its position
 * on the tick grid, so it follows the transport — half speed, half rate. A free-running
 * LFO is specified in Hz, so it has to advance on the elapsed wall time the tick actually
 * took. Deriving both from the BPM's nominal sixteenth, which is what used to happen,
 * made a free LFO's Hz value a lie the moment the speed modifier left 1x: the processor
 * ran at the modified tick rate while it computed increments for the unmodified one.
 *
 * Each track has its own list of LFOs, each moving one of the track's CC sliders around
 * the slider's value, or one of the internal voice's settings around the part's own value
 * (docs/voice-automation.md). (The fixed pair per part and the resonator's LFO were the
 * Volca Drum's, and went with it.)
 */
class LfoProcessor {

    // Keyed by trackIdx * 100 + lfoIdx.
    private val phases = mutableMapOf<Int, Double>()
    private val lastValues = mutableMapOf<Int, Int>()

    // Base ticks since reset. Synced LFOs take their phase from this rather than from an
    // accumulator, so their position is a fact about the transport and cannot drift.
    private var pulse = 0L

    private val rng = Random(System.nanoTime())
    private val activeKeyBuffer = mutableSetOf<Int>()

    fun reset() {
        phases.clear()
        lastValues.clear()
        pulse = 0L
    }

    // Reusable output buffer to avoid per-tick allocation
    private val outputBuffer = mutableListOf<LfoOutput>()

    /**
     * @param elapsedMs wall time this base tick actually took. Free-running LFOs advance
     *   on it; synced ones ignore it.
     */
    fun tick(patch: GlitchPatch, elapsedMs: Double): List<LfoOutput> {
        outputBuffer.clear()
        val now = pulse++
        activeKeyBuffer.clear()
        for (trackIdx in 0 until patch.tracks.size.coerceAtMost(16)) {
            val track = patch.tracks[trackIdx]
            track.genericLfos.forEachIndexed { lfoIdx, lfo ->
                val key = trackIdx * 100 + lfoIdx
                activeKeyBuffer.add(key)
                process(lfo, trackIdx, lfoIdx, key, now, elapsedMs, patch)
            }
        }
        // Forget LFOs that have been removed.
        phases.keys.retainAll(activeKeyBuffer)
        lastValues.keys.retainAll(activeKeyBuffer)
        return outputBuffer
    }

    private fun process(lfo: LfoState, trackIdx: Int, lfoIdx: Int, key: Int, pulse: Long, elapsedMs: Double, patch: GlitchPatch) {
        if (!lfo.enabled) return
        val track = patch.tracks[trackIdx]
        val sliderId = lfo.genericCCSliderId
        val voiceParam = if (sliderId == null) lfo.voiceParam?.takeIf(VoiceTargets::isMovable) else null
        if (sliderId == null && voiceParam == null) return

        val currentPhase = advancePhase(lfo, phases.getOrDefault(key, 0.0), pulse, elapsedMs)
        phases[key] = currentPhase
        val waveValue = GlitchEngine.computeLfoWaveform(lfo.waveform, currentPhase + lfo.phase / 127.0, rng)

        val baseValue = if (sliderId != null) track.genericConfig.ccSliders.find { it.id == sliderId }?.value ?: 64
            else VoiceTargets.control127(patch.internalParts.forChannel(internalChannelForTrack(trackIdx, patch.tracks)), voiceParam!!) ?: 64
        val finalValue = (baseValue + (waveValue * (lfo.depth / 127.0f) * 63).toInt()).coerceIn(0, 127)

        if (finalValue != lastValues.getOrDefault(key, -1)) {
            lastValues[key] = finalValue
            outputBuffer.add(LfoOutput(trackIdx, lfoIdx, finalValue, sliderId, voiceParam))
        }
    }

    /**
     * This tick's phase in cycles, given [stored] — the phase the LFO held on the last one.
     *
     * Synced LFOs re-derive it from [pulse] rather than accumulating, so their position is
     * the transport's and a long set cannot walk it off the grid. The result is stored
     * anyway so that switching a running LFO to free mode carries on from where it is.
     */
    private fun advancePhase(lfo: LfoState, stored: Double, pulse: Long, elapsedMs: Double): Double {
        return if (lfo.sync) {
            // Sync mode: rate maps to clock divisions
            val ticksPerCycle = when {
                lfo.rate < 16 -> 32.0
                lfo.rate < 32 -> 16.0
                lfo.rate < 48 -> 8.0
                lfo.rate < 64 -> 4.0
                lfo.rate < 80 -> 2.0
                lfo.rate < 96 -> 1.0
                lfo.rate < 112 -> 0.5
                else -> 0.25
            }
            pulse / ticksPerCycle
        } else {
            // Free-running: rate 0 = 0.05Hz, rate 127 = 20Hz. Against the time the tick
            // really took, so the Hz value holds whatever the transport is doing.
            val freqHz = 0.05 + (lfo.rate / 127.0) * 19.95
            stored + freqHz * (elapsedMs / 1000.0)
        }
    }
}
