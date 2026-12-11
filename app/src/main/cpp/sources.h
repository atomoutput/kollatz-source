// Where a voice's waveform comes from, when it is not the Walk.
//
// docs/voice-engines.md. A source replaces one line of `Voice::render` — the read of Walk A — and
// nothing else: the contour, the modulator, strikes, fold, decimate, pan, send and the space are
// shared by every source, so each one inherits the horizon and the drift write-back without
// learning either exists.
//
// Written from the published equations (Hénon 1976, Chirikov 1979, Devaney 1984 for the
// gingerbreadman, Lorenz 1963), not from SuperCollider's source, which is GPL (E5).
//
// Like walk.h and parts.h, nothing here includes AAudio or JNI, allocates, locks or throws, so the
// host test compiles it alone.

#ifndef KOLLATZ_SOURCES_H
#define KOLLATZ_SOURCES_H

#include <cmath>
#include <cstdint>

#include "kotlin_random.h"
#include "walk.h"

namespace kollatz {

/**
 * What reads a part's first Walk. **Mirrors `data/VoiceSource.kt`**, and `EngineParamMirrorTest`
 * asserts it: the value crosses JNI as a bare ordinal.
 *
 * Ordered by character, smooth to broken, because CC 87 sweeps this list in order (E9) — so the
 * numbering is the sweep, and it is never reordered.
 */
enum : uint8_t {
    kSourceWalk = 0,
    kSourceBlip = 1,
    kSourceMorph = 2,
    kSourceLorenz = 3,
    kSourceHenon = 4,
    kSourceStandard = 5,
    kSourceGinger = 6,
    kSourceCrackle = 7,
    kSourceBall = 8,
    kSourceDust = 9,
    kSourceCount = 10,
};

/** The sources that are an orbit iterated on a clock: E4's machinery. */
inline bool isOrbitSource(uint8_t s) { return s >= kSourceLorenz && s <= kSourceCrackle; }

/**
 * Whether this build can play [s]. A source it cannot falls back to WALK rather than to silence, so
 * the numbering can be fixed ahead of the phases that fill it in (E9).
 */
inline bool isBuiltSource(uint8_t s) { return s < kSourceCount; }

/**
 * The sources whose living state is an [Orbit]: the maps' restart point, and DUST's generator. A part
 * holds one and a retiring voice hands it back, so successive hits continue rather than repeat.
 */
inline bool usesOrbitMemory(uint8_t s) { return isOrbitSource(s) || s == kSourceDust; }

/** The cap on BLIP's harmonic count, whatever the note: a bound on the work, not on the sound. */
constexpr int kBlipMaxHarmonics = 512;

/** Past this, a state is diverging rather than wandering, and is restarted (E5). */
constexpr double kOrbitLimit = 1.0e3;

/**
 * One Lorenz iteration's step of the system's own time, taken by the midpoint method.
 *
 * Fixed, so an iteration costs the same whatever the settings and `points` means how much of the
 * attractor one pitched cycle traces: 12 points is a short arc, 64 most of a loop round a wing.
 * Measured on the host across ρ 10–60 and σ 4–16: forward Euler at 0.02 diverges above ρ ≈ 45 within
 * a few dozen steps, and the midpoint method is stable there at 0.02 and below. 0.01 keeps a margin.
 */
constexpr double kLorenzStep = 0.01;

inline double wrapTwoPi(double v) {
    const double twoPi = 2.0 * walk_limits::PI;
    v = std::fmod(v, twoPi);
    return v < 0.0 ? v + twoPi : v;
}

/**
 * A chaotic source's living restart point: where the next cycle of a pitched voice begins, and the
 * seed's origin that gravity pulls it back to.
 *
 * The part's memory in the sense D8 gives a Walk's breakpoints: a strike copies it, a pitched voice
 * moves it a little after every cycle (duration drift), and a retiring voice hands it back — so
 * successive hits start from different places on the attractor, and gravity keeps them near the
 * same one. In FREE mode there are no cycles, and what is handed back is simply where the orbit
 * had got to, so a part's notes continue one orbit rather than restarting it.
 *
 * Derived from the Walk's seed, through its own generator stream, so choosing a seed chooses a
 * starting point as well as a waveform.
 */
struct Orbit {
    double x = 0.0;
    double y = 0.0;
    double z = 0.0;
    double ox = 0.0;
    double oy = 0.0;
    double oz = 0.0;
    KotlinRandom rng;
    int64_t seed = 0;
    uint8_t source = 0xff;

    /** Re-derive for [src] under [s], unless that is what this already is. */
    void derive(uint8_t src, int64_t s) {
        if (src == source && s == seed) return;
        source = src;
        seed = s;
        // A stream of its own, so a map's starting point is not the Walk's first breakpoint.
        rng.seedWith(s ^ static_cast<int64_t>(0x5DEECE66DLL));
        const double u1 = rng.nextDouble();
        const double u2 = rng.nextDouble();
        const double u3 = rng.nextDouble();
        switch (src) {
            case kSourceHenon:
                ox = (u1 - 0.5) * 0.4;
                oy = (u2 - 0.5) * 0.2;
                oz = 0.0;
                break;
            case kSourceStandard:
                ox = u1 * 2.0 * walk_limits::PI;
                oy = (u2 - 0.5) * 2.0;
                oz = 0.0;
                break;
            case kSourceGinger:
                ox = (u1 - 0.5) * 3.0;
                oy = (u2 - 0.5) * 3.0;
                oz = 0.0;
                break;
            case kSourceCrackle:
                ox = 0.1 + u1 * 0.4;
                oy = 0.0;
                oz = 0.0;
                break;
            case kSourceLorenz:
                // Off the origin, which is a fixed point: a voice started there would never move.
                ox = 0.1 + (u1 - 0.5) * 10.0;
                oy = (u2 - 0.5) * 10.0;
                oz = 10.0 + u3 * 20.0;
                break;
            default:
                ox = oy = oz = 0.0;
                break;
        }
        x = ox;
        y = oy;
        z = oz;
    }

    /** Back to the seed's origin: the divergence guard's answer. */
    void home() {
        x = ox;
        y = oy;
        z = oz;
    }
};

/** How far one cycle's restart jitter may move each coordinate, at full duration drift. */
inline void jitterScale(uint8_t source, double &sx, double &sy, double &sz) {
    switch (source) {
        case kSourceHenon: sx = 0.2; sy = 0.06; sz = 0.0; break;
        case kSourceStandard: sx = 1.0; sy = 0.5; sz = 0.0; break;
        case kSourceGinger: sx = 0.5; sy = 0.5; sz = 0.0; break;
        case kSourceCrackle: sx = 0.1; sy = 0.0; sz = 0.0; break;
        case kSourceLorenz: sx = 3.0; sy = 3.0; sz = 3.0; break;
        default: sx = sy = sz = 0.0; break;
    }
}

/**
 * The restart point's pull home per cycle. Where gravity is already one of the map's own
 * parameters (Hénon's b, Lorenz's σ) a fixed pull stands in for it.
 */
inline double restartPull(uint8_t source, const WalkParams &p) {
    return (source == kSourceHenon || source == kSourceLorenz) ? 0.1 : static_cast<double>(p.gravity);
}

/**
 * How an orbit is read between iterations, from the drift law's zone (E4): two laws each for step
 * and linear, the fifth for cubic. So CC 80 keeps a meaning on a chaotic part.
 */
enum : uint8_t { kInterpStep = 0, kInterpLinear = 1, kInterpCubic = 2 };

inline uint8_t interpFor(DriftDistribution d) {
    const int z = static_cast<int>(d);
    return z <= 1 ? kInterpStep : (z <= 3 ? kInterpLinear : kInterpCubic);
}

/** One iteration of [source]'s map, with its parameters read from Walk A's (E3). */
inline void iterateOrbit(uint8_t source, const WalkParams &p, double &x, double &y, double &z) {
    const double vd = static_cast<double>(p.valueDrift);
    const double g = static_cast<double>(p.gravity);
    switch (source) {
        case kSourceHenon: {
            // x' = 1 - a x² + y, y' = b x. a from 1.0 (a fixed point) to 1.4 (the classic
            // attractor); b from 0 (the logistic map) to 0.3.
            const double a = 1.0 + 0.4 * vd;
            const double b = 0.3 * g;
            const double nx = 1.0 - a * x * x + y;
            y = b * x;
            x = nx;
            break;
        }
        case kSourceStandard: {
            // p' = p + K sin x, x' = x + p', both taken round the circle. Global chaos from
            // K ≈ 0.97; below it, most starting points ride invariant curves and sound tonal.
            const double k = 4.0 * vd;
            const double np = wrapTwoPi(y + k * std::sin(x));
            x = wrapTwoPi(x + np);
            y = np;
            break;
        }
        case kSourceGinger: {
            // x' = 1 - y + |x| + c, y' = x. The classic map has no parameter; c deforms it.
            const double c = 0.5 * vd;
            const double nx = 1.0 - y + std::fabs(x) + c;
            y = x;
            x = nx;
            break;
        }
        case kSourceCrackle: {
            // y' = |p y - y₋₁ - 0.05|. One parameter from smooth, through period doubling, to
            // noise at 2.
            const double pr = 1.0 + vd;
            const double ny = std::fabs(pr * x - y - 0.05);
            y = x;
            x = ny;
            break;
        }
        case kSourceLorenz: {
            // ẋ = σ(y - x), ẏ = x(ρ - z) - y, ż = xy - βz, one midpoint step of [kLorenzStep].
            const double rho = 10.0 + 50.0 * vd;
            const double sigma = 4.0 + 12.0 * g;
            constexpr double beta = 8.0 / 3.0;
            constexpr double h = kLorenzStep;
            const double mx = x + 0.5 * h * sigma * (y - x);
            const double my = y + 0.5 * h * (x * (rho - z) - y);
            const double mz = z + 0.5 * h * (x * y - beta * z);
            x += h * sigma * (my - mx);
            y += h * (mx * (rho - mz) - my);
            z += h * (mx * my - beta * mz);
            break;
        }
        default:
            break;
    }
}

/** An orbit state as a sample, roughly inside ±1. */
inline float orbitOutput(uint8_t source, const WalkParams &p, double x, double y) {
    double o;
    switch (source) {
        case kSourceHenon:
            o = x / 1.3;
            break;
        case kSourceStandard:
            o = (x - walk_limits::PI) / walk_limits::PI;
            break;
        case kSourceGinger: {
            // Its range grows with c; normalised so the dial changes the shape, not the level.
            const double scale = 1.0 + 0.5 * static_cast<double>(p.valueDrift);
            o = (x - 2.0 * scale) / (6.0 * scale);
            break;
        }
        case kSourceCrackle: {
            // Mostly small and positive, with rare large spikes near p = 2: gain with a soft knee.
            const double s = 8.0 * x;
            o = 2.0 * s / (1.0 + s) - 0.6;
            break;
        }
        case kSourceLorenz:
            o = x / 20.0;
            (void) y;
            break;
        default:
            o = 0.0;
            break;
    }
    if (o > 1.5) o = 1.5;
    if (o < -1.5) o = -1.5;
    return static_cast<float>(o);
}

/**
 * A voice's reading of an orbit source: the state being iterated, the iteration clock, and the
 * last four outputs for interpolation.
 *
 * The clock is the Walk's: position in integer units, one iteration per [UNITS_PER_POINT], so the
 * same increment, the same rate modulation and the same PITCH formula (`noteHz × points`) apply.
 * In PITCH mode a cycle is exactly `points` iterations and then a restart, which is what makes a
 * chaotic orbit a pitched waveform (E4); no read-head correction is needed, unlike a drifting Walk.
 */
struct OrbitVoice {
    double x = 0.0;
    double y = 0.0;
    double z = 0.0;
    int64_t phase = 0;
    int count = 0;
    float h[4] = {};
    Orbit memory;
    /** Divergence restarts since the pool last collected them. */
    uint32_t trips = 0;

    void strike(const Orbit &from, uint8_t source, const WalkParams &p) {
        memory = from;
        x = from.x;
        y = from.y;
        z = from.z;
        phase = 0;
        count = 0;
        const float o = orbitOutput(source, p, x, y);
        for (float &v : h) v = o;
    }

    /** What a retiring voice hands its part: the moved restart point, or in FREE the orbit itself. */
    Orbit handBack(bool pitched) const {
        Orbit m = memory;
        if (!pitched) {
            m.x = x;
            m.y = y;
            m.z = z;
        }
        return m;
    }

    float next(int64_t increment, uint8_t source, const WalkParams &p, bool pitched) {
        phase += increment;
        int guard = 0;
        while (phase >= walk_limits::UNITS_PER_POINT) {
            phase -= walk_limits::UNITS_PER_POINT;
            if (pitched && ++count >= p.points) {
                count = 0;
                cycleEnded(source, p);
                x = memory.x;
                y = memory.y;
                z = memory.z;
            } else {
                iterateOrbit(source, p, x, y, z);
            }
            if (!std::isfinite(x) || !std::isfinite(y) || !std::isfinite(z) ||
                std::fabs(x) > kOrbitLimit || std::fabs(y) > kOrbitLimit ||
                std::fabs(z) > kOrbitLimit) {
                memory.home();
                x = memory.x;
                y = memory.y;
                z = memory.z;
                count = 0;
                trips++;
            }
            h[0] = h[1];
            h[1] = h[2];
            h[2] = h[3];
            h[3] = orbitOutput(source, p, x, y);
            if (++guard >= walk_limits::MAX_CROSSINGS_PER_ADVANCE) {
                phase = 0;
                break;
            }
        }
        const float t = static_cast<float>(static_cast<double>(phase) /
                                           static_cast<double>(walk_limits::UNITS_PER_POINT));
        switch (interpFor(p.distribution)) {
            case kInterpStep:
                return h[3];
            case kInterpLinear:
                return h[2] + (h[3] - h[2]) * t;
            default: {
                // Catmull-Rom between h[1] and h[2]: one iteration later than the others, and smooth.
                const float a = h[0], b = h[1], c = h[2], d = h[3];
                return b + 0.5f * t * (c - a + t * (2.0f * a - 5.0f * b + 4.0f * c - d +
                                                    t * (3.0f * (b - c) + d - a)));
            }
        }
    }

private:
    /** Duration drift moves the restart point; gravity (or its stand-in) leans it home. */
    void cycleEnded(uint8_t source, const WalkParams &p) {
        const double dd = static_cast<double>(p.durationDrift);
        if (dd > 0.0) {
            double sx, sy, sz;
            jitterScale(source, sx, sy, sz);
            memory.x += (static_cast<double>(memory.rng.nextFloat()) * 2.0 - 1.0) * dd * sx;
            memory.y += (static_cast<double>(memory.rng.nextFloat()) * 2.0 - 1.0) * dd * sy;
            memory.z += (static_cast<double>(memory.rng.nextFloat()) * 2.0 - 1.0) * dd * sz;
        }
        const double pull = restartPull(source, p);
        if (pull > 0.0) {
            memory.x += (memory.ox - memory.x) * pull;
            memory.y += (memory.oy - memory.y) * pull;
            memory.z += (memory.oz - memory.z) * pull;
        }
        if (source == kSourceStandard) {
            memory.x = wrapTwoPi(memory.x);
        }
    }
};

/**
 * BALL (docs/voice-engines.md E10): a ball dropped onto a floor that is Walk A, emitting a click at
 * every impact.
 *
 * The ball falls under GRAVITY, 2 to 200 height units a second squared, from one unit above the
 * floor. Each impact reflects its speed relative to the floor, scaled by the restitution (BOUNCE,
 * 0.3 to 0.99), and emits a click as loud as the impact was fast. With the floor still (FLOOR at
 * zero) that is the familiar figure of a dropped ball, each bounce shorter and quieter until it
 * rests; with the floor moving, the floor's own speed goes into each impact, so a shaking floor keeps
 * the ball rattling — the bouncing ball on a vibrating table, one of the textbook chaotic systems.
 *
 * The floor's speed is capped at the speed of the first impact. Otherwise a floor moving at audio
 * rate — PITCH mode puts Walk A at the note — would throw the ball out of hearing for minutes.
 *
 * So is the rebound, which is a ceiling at the height it was dropped from. Measured without it, a
 * shaking floor did what the physics says — Fermi acceleration: each impact added energy, the ball
 * rose to thirteen units in eight seconds and spent three seconds in the air between clicks. True,
 * and useless as an instrument. With the ceiling no flight outlasts the first fall.
 */
struct BallVoice {
    double h = 1.0;
    double v = 0.0;
    double floorPrev = 0.0;
    float click = 0.0f;
    float clickDecay = 0.95f;

    void strike(float floor, int32_t sampleRate) {
        h = static_cast<double>(floor) + 1.0;
        v = 0.0;
        floorPrev = floor;
        click = 0.0f;
        // Half a millisecond: an impact is a click, but a one-sample one is barely heard.
        clickDecay = expf(-1.0f / (0.0005f * static_cast<float>(sampleRate > 0 ? sampleRate : 48000)));
    }

    float next(float floorValue, const WalkParams &p, int32_t sampleRate) {
        const double sr = static_cast<double>(sampleRate > 0 ? sampleRate : 48000);
        const double dt = 1.0 / sr;
        const double gr = static_cast<double>(p.gravity);
        const double g = 2.0 + 198.0 * gr * gr;
        const double e = 0.3 + 0.69 * static_cast<double>(p.valueDrift);
        const double vref = std::sqrt(2.0 * g);
        const double floor = static_cast<double>(floorValue) * static_cast<double>(p.durationDrift);
        double vf = (floor - floorPrev) * sr;
        if (vf > vref) vf = vref;
        if (vf < -vref) vf = -vref;
        floorPrev = floor;
        v -= g * dt;
        h += v * dt;
        float impulse = 0.0f;
        if (h <= floor) {
            const double vr = v - vf;
            h = floor;
            if (vr < 0.0) {
                v = vf - e * vr;
                if (v > vref) v = vref;
                // Below a hundredth of the first impact the ball is resting, not bouncing: without
                // this it would buzz in contact at the sample rate as it came to rest.
                if (-vr > 0.01 * vref) impulse = static_cast<float>(-vr / vref);
            }
        }
        click = click * clickDecay + impulse;
        // Between impacts the click decays geometrically toward zero and would sit in the denormal
        // range, where every multiply is slow: measured, sixteen resting balls ran at 5x real time
        // on the host against 40x for everything else.
        if (fabsf(click) < 1e-20f) click = 0.0f;
        if (click > 2.0f) click = 2.0f;
        return click;
    }
};

/**
 * DUST (E11): impulses at random moments, a Poisson process whose density is one per cycle on average
 * — `rateHz / points` — so PITCH makes the density follow the note and FREE puts it on the horizon:
 * a Geiger counter below, a crackle around it, a hiss above.
 *
 * VALUE DRIFT fades from unipolar impulses (SuperCollider's Dust) to bipolar (Dust2); DURATION DRIFT
 * spreads their sizes. The generator is the part's [Orbit] stream, copied in and handed back, so the
 * same seed and the same note order give the same dust.
 */
struct DustVoice {
    KotlinRandom rng;
    float click = 0.0f;
    float clickDecay = 0.9f;
    /** Impulses fired, and how many of them negative. For the tests; the sound never reads them. */
    uint32_t fired = 0;
    uint32_t firedNegative = 0;

    void strike(const Orbit &from, int32_t sampleRate) {
        rng = from.rng;
        click = 0.0f;
        // A quarter of a millisecond: dense dust is a hiss rather than a whine, and sparse dust is
        // heard as clicks rather than as single samples.
        clickDecay = expf(-1.0f / (0.00025f * static_cast<float>(sampleRate > 0 ? sampleRate : 48000)));
    }

    float next(int64_t increment, const WalkParams &p) {
        const double perSample = static_cast<double>(increment) /
                                 (static_cast<double>(walk_limits::UNITS_PER_POINT) *
                                  static_cast<double>(p.points < 1 ? 1 : p.points));
        float impulse = 0.0f;
        if (rng.nextDouble() < perSample) {
            const float size = 1.0f - p.durationDrift * rng.nextFloat();
            const bool negative = rng.nextFloat() < p.valueDrift * 0.5f;
            impulse = negative ? -size : size;
            fired++;
            if (negative) firedNegative++;
        }
        click = click * clickDecay + impulse;
        if (fabsf(click) < 1e-20f) click = 0.0f;
        if (click > 2.0f) click = 2.0f;
        if (click < -2.0f) click = -2.0f;
        return click;
    }
};

/**
 * BLIP (E11): a band-limited impulse train in closed form. The sum of the first n harmonics' cosines
 * is sin((n + ½)·2πφ) / (2 sin πφ) − ½, divided by n so the pulse peaks at one.
 *
 * VALUE DRIFT sets n from one (a cosine) to as many as fit below Nyquist at this note. The count is
 * fractional — the next harmonic fades in — so sweeping it does not click. Many harmonics is a thin
 * pulse and therefore a quieter one, which is what a band-limited impulse is.
 */
struct BlipVoice {
    double phase = 0.0;

    void strike() { phase = 0.0; }

    float next(int64_t increment, const WalkParams &p) {
        const double cycles = static_cast<double>(increment) /
                              (static_cast<double>(walk_limits::UNITS_PER_POINT) *
                               static_cast<double>(p.points < 1 ? 1 : p.points));
        phase += cycles;
        phase -= std::floor(phase);
        double top = cycles > 0.0 ? 0.5 / cycles : static_cast<double>(kBlipMaxHarmonics);
        if (top > kBlipMaxHarmonics) top = kBlipMaxHarmonics;
        if (top < 1.0) top = 1.0;
        const double n = 1.0 + static_cast<double>(p.valueDrift) * (top - 1.0);
        const int whole = static_cast<int>(n);
        const double part = n - whole;
        const double twoPi = 2.0 * walk_limits::PI;
        const double den = std::sin(walk_limits::PI * phase);
        const double sum = std::fabs(den) < 1e-9
                               ? static_cast<double>(whole)
                               : std::sin((whole + 0.5) * twoPi * phase) / (2.0 * den) - 0.5;
        const double next = part > 0.0 ? part * std::cos((whole + 1) * twoPi * phase) : 0.0;
        return static_cast<float>((sum + next) / n);
    }
};

} // namespace kollatz

#endif // KOLLATZ_SOURCES_H
