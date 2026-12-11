package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.HeadsConfig
import com.atomoutput.kollatz.data.Track

/**
 * Whether a track's playheads may sound, and how loud an extra one plays.
 *
 * One rule for all of them. The extra heads were a parallel copy of the track's trigger path that
 * left out its gates: a muted track went on playing through its other heads, solo on another
 * track did not silence them, and nothing set how loud they were.
 */
object HeadGate {

    /** Whether [track] may sound at all: not muted, and soloed when anything is. Every head obeys it. */
    fun audible(track: Track, anySolo: Boolean): Boolean =
        if (anySolo) track.solo && !track.mute else !track.mute

    /** Whether the track's own playhead sounds: always, unless heads are on and it is switched off. */
    fun mainSounds(heads: HeadsConfig): Boolean = !heads.enabled || heads.mainPlays

    /**
     * The velocity an extra head plays a note written at [velocity] with, at [level] percent; null
     * when it plays nothing. Never 0: a Note On with velocity 0 is a Note Off, which would cut the
     * track's own note at the same pitch.
     */
    fun velocity(velocity: Int, level: Int): Int? {
        if (level <= 0) return null
        return (velocity * level.coerceAtMost(100) / 100).coerceIn(1, 127)
    }
}
