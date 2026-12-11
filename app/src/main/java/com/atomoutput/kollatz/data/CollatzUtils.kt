package com.atomoutput.kollatz.data

object CollatzUtils {
    /** Generate a Collatz sequence starting from [seed] for [length] iterations. */
    fun sequence(seed: Int, length: Int): List<Int> {
        val seq = mutableListOf(seed)
        var n = seed
        repeat(length) {
            n = if (n % 2 == 0) n / 2 else 3 * n + 1
            seq.add(n)
        }
        return seq
    }
}
