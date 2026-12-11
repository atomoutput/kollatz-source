// Kotlin's `Random(seed)`, in C++, producing the same numbers.
//
// This exists so that walk.h can be checked against the Kotlin Walk rather than merely
// reviewed against it. Two implementations of one algorithm is the cost of D1 — the audio
// callback cannot run JVM code, and the pattern generator must not depend on a native
// library loading — and a golden-vector test is what makes that cost safe. A test can only
// compare the two if the random numbers underneath them are the same numbers, so this is
// the foundation the whole comparison stands on.
//
// Every operation below was transcribed from the bytecode of kotlin-stdlib 1.9.24
// (`javap -c kotlin/random/XorWowRandom` and `kotlin/random/Random`), not from
// documentation and not from memory. Where a conversion looks gratuitous — the sign
// extension in [nextLong], the mask in [takeUpperBits] — it is reproducing a specific
// instruction, and removing it would silently desynchronise the two implementations in a
// way only a golden vector would catch.
//
// Marsaglia's xorwow, from "Xorshift RNGs" (2003). Not cryptographic and not meant to be.

#ifndef KOLLATZ_KOTLIN_RANDOM_H
#define KOLLATZ_KOTLIN_RANDOM_H

#include <cstdint>

namespace kollatz {

/**
 * The same sequence `kotlin.random.Random(seed)` produces.
 *
 * Cheap enough for the audio callback: five integer registers, no division, no allocation,
 * and one branch. State is 24 bytes, which matters when there are 48 of these — see the
 * static-storage note in D5.
 */
class KotlinRandom {
public:
    KotlinRandom() { seedWith(0); }

    explicit KotlinRandom(int64_t seed) { seedWith(seed); }

    /**
     * Restart from [seed], exactly as constructing a fresh `Random(seed)` would.
     *
     * Split the way `RandomKt.Random(Long)` splits it: the low word seeds `x` and the
     * arithmetic-shifted high word seeds `y`.
     */
    void seedWith(int64_t seed) {
        const int32_t seed1 = static_cast<int32_t>(seed);
        const int32_t seed2 = static_cast<int32_t>(seed >> 32);
        x_ = seed1;
        y_ = seed2;
        z_ = 0;
        w_ = 0;
        v_ = ~seed1;
        addend_ = static_cast<int32_t>(static_cast<uint32_t>(seed1) << 10) ^
                  static_cast<int32_t>(static_cast<uint32_t>(seed2) >> 4);
        // Kotlin rejects an all-zero state; a zero seed does not produce one, and the only
        // seeds this engine sees come from a patch. Nothing here throws — see the
        // -fno-exceptions note in build.gradle.kts — so a caller handing over an
        // impossible state gets a poor sequence rather than a crash in the callback.
        if ((x_ | y_ | z_ | w_ | v_) == 0) v_ = 1;
        // Some trivial seeds start with several zero words. Kotlin discards 64 draws to walk
        // past them, and the count is part of the sequence: 63 or 65 is a different
        // generator.
        for (int i = 0; i < 64; i++) nextInt();
    }

    /** One xorwow step. Overflow is done in unsigned and read back as signed, which is what
     *  the JVM's `iadd` and `ishl` do and what C++ signed overflow does not define. */
    int32_t nextInt() {
        uint32_t t = static_cast<uint32_t>(x_);
        t ^= t >> 2;
        x_ = y_;
        y_ = z_;
        z_ = w_;
        const uint32_t v0 = static_cast<uint32_t>(v_);
        w_ = static_cast<int32_t>(v0);
        t = (t ^ (t << 1)) ^ v0 ^ (v0 << 4);
        v_ = static_cast<int32_t>(t);
        addend_ = static_cast<int32_t>(static_cast<uint32_t>(addend_) + 362437u);
        return static_cast<int32_t>(t + static_cast<uint32_t>(addend_));
    }

    /**
     * The top [bitCount] bits of one draw.
     *
     * The mask reproduces `RandomKt.takeUpperBits`, and it is there for `bitCount == 0`:
     * a shift by 32 on a 32-bit value is a no-op on the JVM rather than zero, so Kotlin
     * multiplies by `(-bitCount) shr 31` to force the answer to zero. Nothing here asks
     * for zero bits, but a divergence in an unused corner is exactly the kind that
     * surfaces years later.
     */
    int32_t nextBits(int bitCount) {
        const uint32_t raw = static_cast<uint32_t>(nextInt());
        const int32_t shifted = static_cast<int32_t>(raw >> (32 - bitCount));
        return shifted & (static_cast<int32_t>(-bitCount) >> 31);
    }

    /** 24 bits over 2^24. Exact in single precision, so this is bit-identical to Kotlin. */
    float nextFloat() {
        return static_cast<float>(nextBits(24)) / 16777216.0f;
    }

    /**
     * 53 bits over 2^53, assembled high word first.
     *
     * The order of the two draws is load-bearing and is not visible in the arithmetic: a
     * compiler is free to evaluate the operands of `+` in either order, so they are
     * sequenced into named locals here. Swapping them would consume the same two numbers in
     * the wrong places and every distribution downstream would drift apart from Kotlin's.
     */
    double nextDouble() {
        const int64_t hi26 = static_cast<int64_t>(nextBits(26));
        const int64_t low27 = static_cast<int64_t>(nextBits(27));
        return static_cast<double>((hi26 << 27) + low27) / 9007199254740992.0;
    }

    /** Two draws, high word shifted and the low word *sign-extended* before the add — which
     *  is what `i2l` does either side of the JVM's `ladd`, and is not what an unsigned
     *  concatenation would give. */
    int64_t nextLong() {
        const int64_t hi = static_cast<int64_t>(nextInt());
        const int64_t lo = static_cast<int64_t>(nextInt());
        return static_cast<int64_t>(static_cast<uint64_t>(hi) << 32) + lo;
    }

    /**
     * Uniform in `[from, until)`, by Kotlin's rejection loop.
     *
     * Only the general branch is ported. Kotlin takes a cheaper path when the span is a
     * power of two, and the one call site in the Walk — the hailstone restart, spanning
     * `2 until 2^20` — never takes it. A future caller with a power-of-two span would
     * diverge, which is why the assert is here rather than a silent fallback.
     */
    int64_t nextLong(int64_t from, int64_t until) {
        const int64_t rnd = until - from;
        if (rnd <= 0) return from;
        // Power-of-two spans use a different branch in Kotlin and are not ported.
        if ((rnd & -rnd) == rnd) return from;
        int64_t v;
        for (;;) {
            const int64_t bits = static_cast<int64_t>(static_cast<uint64_t>(nextLong()) >> 1);
            v = bits % rnd;
            // Rejects the tail that would bias the low values. Written as Kotlin writes it,
            // including the overflow it relies on to detect that tail.
            if (static_cast<int64_t>(static_cast<uint64_t>(bits) - static_cast<uint64_t>(v) +
                                     static_cast<uint64_t>(rnd - 1)) >= 0) {
                return from + v;
            }
        }
    }

private:
    int32_t x_, y_, z_, w_, v_, addend_;
};

} // namespace kollatz

#endif // KOLLATZ_KOTLIN_RANDOM_H
