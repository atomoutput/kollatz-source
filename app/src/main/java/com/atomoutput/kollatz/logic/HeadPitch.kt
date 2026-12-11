package com.atomoutput.kollatz.logic

/**
 * The note an extra playhead (HEADS 1–3) plays for a step's [pitch].
 *
 * Unchanged unless the head transposes or inverts: a head with nothing set plays exactly what the
 * track plays, on the same part. It used to snap every note to the project's scale pool, which spans
 * octaves 3 to 5, so a drum's note 36 came out at 48: on the internal voice, where the note tunes a
 * machine, a head played its kick an octave up, a different-sounding drum whatever machine was set.
 *
 * Transposed or inverted, the note is moved and then put on the nearest note of the scale ([root]
 * and its [degrees], semitones above it) in the register it landed in, never pulled into another
 * octave. A chromatic scale leaves it where it landed.
 */
object HeadPitch {

    fun of(pitch: Int, octave: Int, semitone: Int, invert: Boolean, mid: Int, root: Int, degrees: List<Int>): Int {
        if (octave == 0 && semitone == 0 && !invert) return pitch
        var t = pitch
        if (invert) t = mid * 2 - t
        t += octave * 12 + semitone
        return snap(t.coerceIn(0, 127), root, degrees)
    }

    /** [note] on the nearest note of the scale, the lower of two as near; itself if it is in it. */
    fun snap(note: Int, root: Int, degrees: List<Int>): Int {
        val classes = degrees.map { (root + it).mod(12) }.toSet()
        if (classes.isEmpty() || classes.size == 12) return note
        for (d in 0..6) {
            val down = note - d
            if (down in 0..127 && down.mod(12) in classes) return down
            val up = note + d
            if (up in 0..127 && up.mod(12) in classes) return up
        }
        return note
    }
}
