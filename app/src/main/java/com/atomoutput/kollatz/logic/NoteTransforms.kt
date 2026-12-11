package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.StepNote
import com.atomoutput.kollatz.data.Track
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Whole-selection edits for the piano roll: the things a phrase is turned into rather than
 * the values of one note.
 *
 * Each takes the notes keyed `(step, pitch)` it applies to and returns the track with them
 * changed; the selection is empty-safe and ignores keys with no note. Time is in 48ths of a
 * step from the start of the track, as [NoteEdits.relocate] places notes, so a note's offset
 * into its step moves with it.
 */
object NoteTransforms {

    private const val STEP = StepNote.STEP

    /** The selection's notes, each with its key and its start from the top of the track. */
    private class Placed(val key: Pair<Int, Int>, val note: StepNote) {
        val start: Int get() = key.first * STEP + note.offset
        val end: Int get() = start + note.length
    }

    private fun placed(track: Track, notes: Collection<Pair<Int, Int>>): List<Placed> =
        notes.mapNotNull { key -> track.steps.getOrNull(key.first)?.noteAt(key.second)?.let { Placed(key, it) } }
            .sortedWith(compareBy({ it.start }, { it.key.second }))

    /** Up or down by [semitones]. */
    fun transpose(track: Track, notes: Set<Pair<Int, Int>>, semitones: Int): Track =
        NoteEdits.moveUnits(track, notes, 0, semitones)

    /** Each pitch mirrored about the middle of the selection's range: the highest becomes the lowest. */
    fun invert(track: Track, notes: Set<Pair<Int, Int>>): Track {
        val sel = placed(track, notes)
        if (sel.isEmpty()) return track
        val lo = sel.minOf { it.key.second }
        val hi = sel.maxOf { it.key.second }
        return NoteEdits.relocate(track, sel.associate { it.key to (it.start to lo + hi - it.key.second) })
    }

    /**
     * The phrase played backwards, within the time it already spans: a note that ended last
     * starts first, each keeping its length.
     */
    fun reverse(track: Track, notes: Set<Pair<Int, Int>>): Track {
        val sel = placed(track, notes)
        if (sel.isEmpty()) return track
        val first = sel.minOf { it.start }
        val last = sel.maxOf { it.end }
        return NoteEdits.relocate(track, sel.associate { it.key to ((first + last - it.end).coerceAtLeast(first) to it.key.second) })
    }

    /**
     * Each note held until the next one in the selection starts, so the line is joined up. A
     * chord's notes all reach the next start after theirs; the last notes keep their lengths.
     */
    fun legato(track: Track, notes: Set<Pair<Int, Int>>): Track {
        val sel = placed(track, notes)
        val starts = sel.map { it.start }.distinct().sorted()
        val lengthOf = sel.associate { p ->
            val next = starts.firstOrNull { it > p.start }
            p.key to (if (next == null) p.note.length else next - p.start)
        }
        var out = track
        for ((key, length) in lengthOf) out = NoteEdits.edit(out, listOf(key)) { it.copy(length = length) }
        return out
    }

    /** Each pitch moved to the nearest in [pool], upwards on a tie. Unchanged when [pool] is empty. */
    fun snapToScale(track: Track, notes: Set<Pair<Int, Int>>, pool: List<Int>): Track {
        if (pool.isEmpty()) return track
        val sorted = pool.sorted()
        val sel = placed(track, notes)
        return NoteEdits.relocate(track, sel.associate { p -> p.key to (p.start to nearest(sorted, p.key.second)) })
    }

    private fun nearest(sorted: List<Int>, pitch: Int): Int =
        sorted.minWith(compareBy<Int> { kotlin.math.abs(it - pitch) }.thenByDescending { it })

    /**
     * Velocities nudged at random by up to [amount] of their range either way, so a line that
     * was drawn at one velocity stops sounding typed. [random] decides; pass a seeded one for
     * a repeatable result.
     */
    fun humanize(track: Track, notes: Set<Pair<Int, Int>>, amount: Float, random: Random): Track {
        val reach = (amount.coerceIn(0f, 1f) * 30).roundToInt()
        if (reach == 0) return track
        val sel = placed(track, notes)
        var out = track
        for (p in sel) {
            val v = (p.note.velocity + random.nextInt(-reach, reach + 1)).coerceIn(1, 127)
            out = NoteEdits.edit(out, listOf(p.key)) { it.copy(velocity = v) }
        }
        return out
    }

    /**
     * Velocities along a line across the selection's time: rising from quiet to its loudest
     * note, or falling from it. Notes that start together share a velocity.
     */
    fun ramp(track: Track, notes: Set<Pair<Int, Int>>, rising: Boolean): Track {
        val sel = placed(track, notes)
        if (sel.isEmpty()) return track
        val top = sel.maxOf { it.note.velocity }
        val floor = (top * 0.35f).roundToInt().coerceAtLeast(1)
        val starts = sel.map { it.start }.distinct().sorted()
        var out = track
        for (p in sel) {
            val i = starts.indexOf(p.start)
            val f = if (starts.size < 2) 1f else i / (starts.size - 1).toFloat()
            val along = if (rising) f else 1f - f
            val v = (floor + (top - floor) * along).roundToInt().coerceIn(1, 127)
            out = NoteEdits.edit(out, listOf(p.key)) { it.copy(velocity = v) }
        }
        return out
    }

    /**
     * Notes that start together spread out by pitch, [spread] 48ths apart: lowest first when
     * [down], as a downstroke on a guitar, highest first otherwise. A chord cannot spread past
     * its own step.
     */
    fun strum(track: Track, notes: Set<Pair<Int, Int>>, spread: Int, down: Boolean = true): Track {
        val sel = placed(track, notes)
        val destinations = mutableMapOf<Pair<Int, Int>, Pair<Int, Int>>()
        for ((_, chord) in sel.groupBy { it.start }) {
            if (chord.size < 2) continue
            val order = if (down) chord.sortedBy { it.key.second } else chord.sortedByDescending { it.key.second }
            order.forEachIndexed { i, p ->
                val offset = (p.note.offset + i * spread).coerceAtMost(STEP - 1)
                destinations[p.key] = (p.key.first * STEP + offset) to p.key.second
            }
        }
        return NoteEdits.relocate(track, destinations)
    }

    /**
     * A chord built on each selected note, from the notes of [pool] above it: the third and
     * fifth, and the seventh with [seventh]. Where [pool] is every semitone there are no scale
     * degrees to count, so the chord is a major one. Each new note copies its root's length,
     * velocity, offset and chance.
     */
    fun chord(track: Track, notes: Set<Pair<Int, Int>>, pool: List<Int>, seventh: Boolean): Track {
        val sel = placed(track, notes)
        val sorted = pool.distinct().sorted()
        val chromatic = sorted.size >= 12 && sorted.map { it % 12 }.toSet().size == 12
        var out = track
        for (p in sel) {
            val root = p.key.second
            val tones = if (chromatic || sorted.isEmpty()) {
                listOfNotNull(root + 4, root + 7, if (seventh) root + 10 else null)
            } else {
                val i = sorted.indexOf(nearest(sorted, root))
                listOfNotNull(sorted.getOrNull(i + 2), sorted.getOrNull(i + 4), if (seventh) sorted.getOrNull(i + 6) else null)
            }
            for (t in tones.filter { it in 0..127 && it != root }) out = NoteEdits.add(out, p.key.first, p.note.copy(pitch = t))
        }
        return out
    }

    /** The selection played again straight after itself, where the track has room. */
    fun repeat(track: Track, notes: Set<Pair<Int, Int>>): Track {
        val sel = placed(track, notes)
        if (sel.isEmpty()) return track
        val clipboard = NoteEdits.copy(track, sel.map { it.key }.toSet())
        val firstStep = sel.minOf { it.key.first }
        val span = sel.maxOf { it.key.first } - firstStep + 1
        return NoteEdits.paste(track, clipboard, firstStep + span, sel.minOf { it.key.second })
    }
}
