// The Walk, at audio rate.
//
// A port of logic/Walk.kt and data/WalkParams.kt, and deliberately a transcription rather
// than a rewrite: same field order, same arithmetic, same order of draws from the same
// generator. Where the Kotlin does something that looks incidental — scaling the initial
// duration spread by the drift, folding rather than clamping, resetting the hailstone
// trajectory to zero — the reason is in the comment above it there, and the behaviour is
// load-bearing here for the same reason.
//
// Two implementations exist because the audio callback cannot run JVM code and the pattern
// generator must keep working when the native library does not load (D1). What keeps them
// honest is src/test/cpp/walk_test.cpp, which renders both and compares: bit for bit under
// the two integer drift laws, and inside a tolerance under the three that go through libm.
//
// Nothing here allocates, locks, throws or touches the heap. The arrays are fixed at
// MAX_POINTS so that a `points` change is a re-derivation rather than a reallocation, which
// is what lets `retune` be called from a control thread's message on the callback's own
// thread with no handshake.
//
// This file must not include AAudio, JNI or android/log — the host test compiles it alone,
// and that is what makes the DSP testable at all.

#ifndef KOLLATZ_WALK_H
#define KOLLATZ_WALK_H

#include <cmath>
#include <cstdint>

#include "kotlin_random.h"

namespace kollatz {

/**
 * The law a drift step obeys. Order matches `data.DriftDistribution` because the golden
 * vectors encode it as an ordinal.
 */
enum class DriftDistribution : int {
    UNIFORM = 0,
    GAUSSIAN = 1,
    CAUCHY = 2,
    ARCSINE = 3,
    HAILSTONE = 4,
};

/** Shared bounds. Mirrors `WalkParams.Companion`. */
namespace walk_limits {

constexpr int MIN_POINTS = 2;
constexpr int MAX_POINTS = 64;

constexpr float MIN_RATE_HZ = 0.01f;

/**
 * Two breakpoints per sample at the highest rate a phone stream runs at.
 *
 * Raised from the Kotlin side's original 20 kHz for D3. That figure was the top of hearing,
 * which is the right ceiling for a Walk whose crossings are *events* — but as a waveform the
 * audible thing is the cycle, at `rateHz / points`, so 20 kHz capped a 64-point voice at
 * 312 Hz, below middle C. Above roughly one breakpoint per two samples the segments are
 * gone and what is left is aliasing; that is intrinsic to the method and is not corrected.
 */
constexpr float MAX_RATE_HZ = 96000.0f;

constexpr float HORIZON_HZ = 20.0f;

/** Position units in one nominal breakpoint. See the Kotlin companion for the derivation. */
constexpr int64_t UNITS_PER_POINT = static_cast<int64_t>(1) << 32;

/** A zero-length breakpoint is an infinite loop, so no breakpoint may reach zero. */
constexpr int64_t MIN_DURATION_UNITS = static_cast<int64_t>(1) << 12;

constexpr float MIN_DURATION_SCALE = 0.2f;
constexpr float MAX_DURATION_SCALE = 3.0f;

/** Bounds the work one advance can do, so a bad argument is slow rather than fatal. */
constexpr int MAX_CROSSINGS_PER_ADVANCE = 8192;

/** A halving relative to a 3n+1 climb, in log space: 1 / log2(3). The asymmetry is the sound. */
constexpr float HAILSTONE_DESCENT = 0.6309298f;

constexpr int64_t HAILSTONE_CEILING = static_cast<int64_t>(1) << 50;

constexpr double PI = 3.141592653589793;

} // namespace walk_limits

/**
 * A value off a wire or out of a file, made safe.
 *
 * Written as a comparison against NaN rather than std::clamp so that a NaN arriving from a corrupt
 * patch lands at zero instead of propagating into every breakpoint.
 */
inline float clampUnit(float v) {
    if (!(v > 0.0f)) return 0.0f;
    return v > 1.0f ? 1.0f : v;
}

/** The same, for a control that has a sign. A non-finite value is no modulation rather than all. */
inline float clampBipolar(float v) {
    if (!std::isfinite(v)) return 0.0f;
    if (v < -1.0f) return -1.0f;
    return v > 1.0f ? 1.0f : v;
}

/**
 * Reflect [x] into [lo, hi], however far outside it starts.
 *
 * Total for any finite input, which is what CAUCHY requires: a single `if (x > hi)`
 * reflection only works while the overshoot is smaller than the range, and a heavy tail
 * routinely produces one that is not.
 */
inline float walkFold(float x, float lo, float hi) {
    const float span = hi - lo;
    if (span <= 0.0f || !std::isfinite(x)) return lo;
    const float period = 2.0f * span;
    float t = std::fmod(x - lo, period);
    if (t < 0.0f) t += period;
    return lo + (t <= span ? t : period - t);
}

/** How far a breakpoint may wander, and by what law. Mirrors `data.WalkParams`. */
struct WalkParams {
    int points = 12;
    float rateHz = 2.0f;
    float valueDrift = 0.1f;
    float durationDrift = 0.1f;
    DriftDistribution distribution = DriftDistribution::UNIFORM;
    float gravity = 0.2f;
    int64_t seed = 0;

    // crossingsPerStep is deliberately absent: it is the grid-relative twin of rateHz and
    // belongs to the pattern generator. Carrying it here would invite deriving one from the
    // other, which is the thing the two fields exist to prevent.

    /** This, with every field inside the range the engine can actually run. */
    WalkParams bounded() const {
        WalkParams b = *this;
        if (b.points < walk_limits::MIN_POINTS) b.points = walk_limits::MIN_POINTS;
        if (b.points > walk_limits::MAX_POINTS) b.points = walk_limits::MAX_POINTS;
        if (!(b.rateHz >= walk_limits::MIN_RATE_HZ)) b.rateHz = walk_limits::MIN_RATE_HZ;
        if (b.rateHz > walk_limits::MAX_RATE_HZ) b.rateHz = walk_limits::MAX_RATE_HZ;
        b.valueDrift = clamp01(b.valueDrift);
        b.durationDrift = clamp01(b.durationDrift);
        b.gravity = clamp01(b.gravity);
        return b;
    }

    /** True when the list is frozen and the Walk is an ordinary cyclic sequence. */
    bool isLocked() const { return valueDrift == 0.0f && durationDrift == 0.0f; }

    /** Cycles of the whole list per second — the fundamental, once there is one. */
    float cycleHz() const {
        return rateHz / static_cast<float>(points < 1 ? 1 : points);
    }

private:
    static float clamp01(float v) { return clampUnit(v); }
};

/**
 * A read head crossing a drifting list of breakpoints.
 *
 * Position is exact: held in integer units, never in a float accumulator, so a drone left
 * running does not slide off pitch. The one floating-point step is turning a rate in hertz
 * into an increment per sample, which happens in [incrementPerSample] when the rate changes.
 *
 * Not thread-safe. One Walk belongs to one voice on one thread, and in this engine that
 * thread is the audio callback.
 */
class Walk {
public:
    Walk() : params_(WalkParams().bounded()) { reset(); }

    explicit Walk(const WalkParams &params) : params_(params.bounded()) { reset(); }

    /**
     * Return to the beginning of this seed's universe.
     *
     * Re-derives the breakpoints rather than remembering them, so a Walk reset after an hour
     * of drift is identical to one just constructed. That is what makes a seed a description
     * of the instrument rather than of its first few seconds.
     */
    void reset() {
        const WalkParams p = params_;
        rng_.seedWith(p.seed);
        for (int i = 0; i < p.points; i++) {
            values_[i] = rng_.nextFloat() * 2.0f - 1.0f;
            origins_[i] = values_[i];
            // Nominal length, spread by up to ±40% — but only as far as the duration drift
            // allows, or a fully locked Walk phases against the step grid instead of
            // repeating. The widening to double, and the truncation after it, are Kotlin's.
            const double spread =
                1.0 + static_cast<double>(rng_.nextFloat() - 0.5f) * 0.8 *
                          static_cast<double>(p.durationDrift);
            const int64_t d = static_cast<int64_t>(
                static_cast<double>(walk_limits::UNITS_PER_POINT) * spread);
            durations_[i] = d < walk_limits::MIN_DURATION_UNITS
                                ? walk_limits::MIN_DURATION_UNITS
                                : d;
        }
        // After the draws, not instead of them: the generator must be left in the same state
        // whether or not this Walk is an amplitude contour, or anchoring one voice's envelope
        // would change every seed's meaning.
        if (anchored_) {
            values_[0] = 0.0f;
            origins_[0] = 0.0f;
        }
        cycleUnits_ = 0;
        for (int i = 0; i < p.points; i++) cycleUnits_ += durations_[i];
        index_ = 0;
        offset_ = 0;
        // Zero forces the first draw to seed a trajectory, so the hailstone walk resets with
        // everything else and a seed still describes the whole instrument.
        hailstoneN_ = 0;
    }

    /**
     * Adopt new parameters, keeping the head where it is.
     *
     * The head's position survives so that turning the rate knob — the instrument's main
     * gesture — sweeps continuously instead of restarting on every touch. A change to
     * `points` or `seed` cannot be absorbed that way and re-derives the list, which is why
     * neither is a legal modulation target (D2).
     */
    void retune(const WalkParams &next) {
        const WalkParams b = next.bounded();
        const bool restructured = b.points != params_.points || b.seed != params_.seed;
        params_ = b;
        if (restructured) reset();
    }

    /**
     * Send the head back to the start of the list, keeping the list itself.
     *
     * What retriggering an envelope is. [reset] re-derives the breakpoints and would throw away
     * everything the part has drifted; this keeps the drift and only moves the read head, so a
     * contour that has been evolving across a phrase starts each note at its beginning rather
     * than wherever the last one stopped.
     */
    void rewind() {
        index_ = 0;
        offset_ = 0;
    }

    /**
     * Pin breakpoint zero to silence, and keep it there.
     *
     * For a Walk used as an amplitude contour, and it is the difference between an envelope and
     * a click. The list is circular, so the head starts at breakpoint zero and returns to it —
     * pinning that one point therefore pins *both* ends of the contour to silence, and a note
     * that begins and ends at zero neither snaps on nor cuts off.
     *
     * Excluded from drift as well as from the initial draw, because a pinned point that then
     * wandered would put the click back a few notes later. Gravity is not enough on its own: it
     * pulls toward the origin without ever arriving.
     *
     * Deliberately not a [WalkParams] field. It is a statement about what this Walk is *for*,
     * made by the voice that owns it, and WalkParams mirrors a serialized Kotlin type that
     * knows nothing about amplitude.
     */
    void anchorAtZero() {
        anchored_ = true;
        values_[0] = 0.0f;
        origins_[0] = 0.0f;
    }

    bool isAnchored() const { return anchored_; }

    /**
     * Move the drift bounds while the head keeps running.
     *
     * The modulation bus's only door into a sounding Walk, and the shape of it *is* D2: none of
     * these three can restructure the breakpoint list, so there is nothing to re-derive and this
     * is three stores rather than a retune. `points` and `seed` have no equivalent and never will,
     * which is why they are not modulation targets.
     */
    void setDrift(float valueDrift, float durationDrift, float gravity) {
        params_.valueDrift = clampUnit(valueDrift);
        params_.durationDrift = clampUnit(durationDrift);
        params_.gravity = clampUnit(gravity);
    }

    const WalkParams &params() const { return params_; }

    /**
     * Move the head [units] forward, calling [onCross] once per breakpoint passed.
     *
     * The callback is where a note gets triggered below the horizon and where nothing happens
     * above it — a caller rendering audio passes nothing and reads [value] instead. It
     * receives the index and value of the breakpoint just arrived at, *after* that breakpoint
     * has drifted, since the drift is what the arrival consists of.
     */
    template <typename OnCross>
    void advance(int64_t units, OnCross onCross) {
        if (units <= 0) return;
        int64_t remaining = units;
        int crossings = 0;
        while (remaining > 0) {
            const int64_t segment = durations_[index_];
            const int64_t left = segment - offset_;
            if (remaining < left) {
                offset_ += remaining;
                return;
            }
            remaining -= left;
            index_ = (index_ + 1 >= params_.points) ? 0 : index_ + 1;
            offset_ = 0;
            drift(index_);
            onCross(index_, values_[index_]);
            if (++crossings >= walk_limits::MAX_CROSSINGS_PER_ADVANCE) return;
        }
    }

    /** The audio-rate traversal: no callback, because a crossing above the horizon is not an
     *  event. Compiles to the same loop with the call elided. */
    void advance(int64_t units) {
        advance(units, [](int, float) {});
    }

    /**
     * The head's current output, linearly interpolated between the breakpoint it has passed
     * and the one it is heading for. This is the sample.
     *
     * Linear rather than cubic on purpose: the straight segments between breakpoints are what
     * a GENDYN waveform *is*, and smoothing them would round off the discontinuities that give
     * it its character.
     *
     * The division is a double divide per sample per voice and stays that way. Caching a
     * reciprocal at each crossing was considered and rejected: it changes the arithmetic, so
     * it would cost the bit-exact comparison against Kotlin, and at 16 voices it saves
     * something under one percent of one core.
     */
    float value() const {
        const int64_t segment = durations_[index_];
        if (segment <= 0) return values_[index_];
        const int next = (index_ + 1 >= params_.points) ? 0 : index_ + 1;
        const float t = static_cast<float>(static_cast<double>(offset_) /
                                           static_cast<double>(segment));
        return values_[index_] + (values_[next] - values_[index_]) * t;
    }

    int currentIndex() const { return index_; }

    /** How far through the current breakpoint the head is, in position units. For display. */
    int64_t currentOffsetUnits() const { return offset_; }

    /** Breakpoint [i]'s value, where it started, and its duration. For display, not for sound. */
    float valueAt(int i) const { return values_[i]; }
    float originAt(int i) const { return origins_[i]; }
    int64_t durationAt(int i) const { return durations_[i]; }

    int64_t currentDurationUnits() const { return durations_[index_]; }

    /**
     * The length of one whole traversal of the list, in position units.
     *
     * Nominally `points * UNITS_PER_POINT`, and exactly that for a Walk whose durations are
     * locked. Duration drift moves it, and nothing pulls it back — gravity acts on values only,
     * and the durations fold inside [MIN_DURATION_SCALE, MAX_DURATION_SCALE], a range whose
     * middle is 1.6 rather than 1. A voice that wants its cycle to be a *pitch* therefore
     * divides by this rather than trusting the nominal figure (see `Voice::render`).
     *
     * Kept as a running sum, updated where a duration changes, so reading it costs nothing. The
     * Kotlin Walk has no equivalent and needs none: a pattern has no pitch to hold.
     */
    int64_t cycleUnits() const { return cycleUnits_; }

    /**
     * Position units the head moves per audio sample at [rateHz].
     *
     * The only floating-point arithmetic in the traversal, deliberately confined here: call
     * it when the rate changes, keep the result, add it per sample. Rounds to nearest rather
     * than truncating, which at the slow end of the horizon is the difference between a very
     * long breakpoint and a stationary head.
     */
    static int64_t incrementPerSample(float rateHz, int sampleRate) {
        if (sampleRate <= 0) return 0;
        const double exact = static_cast<double>(rateHz) *
                             static_cast<double>(walk_limits::UNITS_PER_POINT) /
                             static_cast<double>(sampleRate);
        // floor(x + 0.5) is what Kotlin's Math.round does for the non-negative values this
        // can produce; llround would round halves the other way.
        const double rounded = std::floor(exact + 0.5);
        return rounded < 0.0 ? 0 : static_cast<int64_t>(rounded);
    }

private:
    /**
     * Move breakpoint [i] by one bounded random step.
     *
     * Values fold rather than clamp. Clamping would let a point that reached the edge *stay*
     * there — every subsequent outward step is a no-op — so with a wide drift the whole list
     * collects at ±1 within seconds and the Walk flattens into a square wave.
     */
    void drift(int i) {
        if (anchored_ && i == 0) return;
        const WalkParams &p = params_;
        if (p.valueDrift > 0.0f) {
            const float step = sample(p.distribution) * p.valueDrift;
            // Wander, then lean home. Without the second term this is an unbiased walk and
            // the point never comes back, which is why a drifting pattern stops sounding like
            // a phrase and starts sounding like weather.
            const float wandered = walkFold(values_[i] + step, -1.0f, 1.0f);
            values_[i] = p.gravity > 0.0f
                             ? walkFold(wandered + (origins_[i] - wandered) * p.gravity,
                                        -1.0f, 1.0f)
                             : wandered;
        }
        if (p.durationDrift > 0.0f) {
            const float step = sample(p.distribution) * p.durationDrift;
            const double nominal = static_cast<double>(durations_[i]) /
                                   static_cast<double>(walk_limits::UNITS_PER_POINT);
            const float folded = walkFold(static_cast<float>(nominal + static_cast<double>(step)),
                                          walk_limits::MIN_DURATION_SCALE,
                                          walk_limits::MAX_DURATION_SCALE);
            const int64_t d = static_cast<int64_t>(
                static_cast<double>(folded) * static_cast<double>(walk_limits::UNITS_PER_POINT));
            const int64_t next = d < walk_limits::MIN_DURATION_UNITS
                                     ? walk_limits::MIN_DURATION_UNITS
                                     : d;
            cycleUnits_ += next - durations_[i];
            durations_[i] = next;
        }
    }

    /**
     * One draw in roughly [-1, 1], by the chosen law.
     *
     * "Roughly" because CAUCHY is unbounded by definition — that is the entire point of
     * choosing it — so its tail is left long and [walkFold] deals with whatever comes out.
     * Non-finite draws are replaced rather than propagated: a NaN in a breakpoint is silence
     * for the rest of the session, which is a far worse outcome than one dull step.
     *
     * **This guard is why the library is not built with -ffast-math.** That flag implies
     * -ffinite-math-only, under which the compiler may assume the check below can never fail
     * and delete it. See CMakeLists.txt.
     */
    float sample(DriftDistribution distribution) {
        float raw;
        switch (distribution) {
            case DriftDistribution::UNIFORM:
                raw = rng_.nextFloat() * 2.0f - 1.0f;
                break;

            case DriftDistribution::GAUSSIAN: {
                // Box-Muller, one of the pair. u1 is kept off zero so log stays finite.
                double u1 = rng_.nextDouble();
                if (!(u1 >= 1e-12)) u1 = 1e-12;
                const double u2 = rng_.nextDouble();
                raw = static_cast<float>(std::sqrt(-2.0 * std::log(u1)) *
                                         std::cos(2.0 * walk_limits::PI * u2) / 3.0);
                break;
            }

            case DriftDistribution::CAUCHY: {
                // Held off the poles at ±π/2, where tan runs away to infinity.
                double u = rng_.nextDouble();
                if (!(u >= 1e-6)) u = 1e-6;
                if (u > 1.0 - 1e-6) u = 1.0 - 1e-6;
                raw = static_cast<float>(std::tan(walk_limits::PI * (u - 0.5)) / 8.0);
                break;
            }

            case DriftDistribution::ARCSINE: {
                // Density piles up at the ends and hollows out in the middle.
                const double u = rng_.nextDouble();
                raw = static_cast<float>(2.0 * std::asin(2.0 * u - 1.0) / walk_limits::PI);
                break;
            }

            case DriftDistribution::HAILSTONE:
            default:
                raw = hailstoneStep();
                break;
        }
        return std::isfinite(raw) ? raw : 0.0f;
    }

    /**
     * One step of a Collatz trajectory, measured the way it is actually shaped.
     *
     * Taking the parity as a coin flip would waste the sequence. What makes a hailstone
     * sequence sound like anything is its behaviour in log space: halving descends by a fixed
     * amount, while 3n+1 climbs by log2(3) ≈ 1.585 — more than a single halving takes away.
     * Scaled so the climb is one, a descent is 0.631.
     *
     * Every trajectory eventually falls into 4 → 2 → 1, which would leave the drift
     * oscillating in a three-cycle forever, so reaching one draws a fresh starting number.
     * Stopping times vary enormously between neighbouring integers, so each restart hands
     * over a phrase of a genuinely different length.
     */
    float hailstoneStep() {
        if (hailstoneN_ <= 1 || hailstoneN_ > walk_limits::HAILSTONE_CEILING) {
            // 3n+1 grows without bound in principle; the ceiling keeps it inside 64 bits no
            // matter how long a climb runs, and reads as just another restart.
            hailstoneN_ = rng_.nextLong(2, static_cast<int64_t>(1) << 20);
        }
        if (hailstoneN_ % 2 == 0) {
            hailstoneN_ /= 2;
            return -walk_limits::HAILSTONE_DESCENT;
        }
        hailstoneN_ = 3 * hailstoneN_ + 1;
        return 1.0f;
    }

    WalkParams params_;

    float values_[walk_limits::MAX_POINTS] = {};
    /** Where each breakpoint started, which is where gravity pulls it back to. Held rather
     *  than re-derived because the pull happens on every crossing. */
    float origins_[walk_limits::MAX_POINTS] = {};
    int64_t durations_[walk_limits::MAX_POINTS] = {};

    int index_ = 0;
    /** See [anchorAtZero]. Sits here rather than at the end so it costs no more storage. */
    bool anchored_ = false;
    int64_t offset_ = 0;
    KotlinRandom rng_;
    int64_t hailstoneN_ = 0;
    /** See [cycleUnits]. */
    int64_t cycleUnits_ = 0;
};

} // namespace kollatz

#endif // KOLLATZ_WALK_H
