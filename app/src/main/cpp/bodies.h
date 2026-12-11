// What a voice plays into, after its contour: docs/voice-engines.md E6 to E8.
//
// Walk B shapes the *excitation* and the body's own decay makes the tail, which is how a struck
// object works. Fold and decimate stay before the body, so a folded Hénon into a string is a folded
// Hénon into a string.
//
// Like the other headers here, no AAudio and no JNI, nothing allocates, and the host test compiles
// it alone.

#ifndef KOLLATZ_BODIES_H
#define KOLLATZ_BODIES_H

#include <cmath>
#include <cstdint>
#include <cstring>

#include "walk.h"

namespace kollatz {

/**
 * Which resonator a voice plays into. **Mirrors `data/VoiceBody.kt`**; `EngineParamMirrorTest`
 * asserts it. NONE is the default and costs nothing: a voice without a body retires on its contour
 * exactly as it always has.
 */
enum : uint8_t {
    kBodyNone = 0,
    kBodyString = 1,
    kBodyBank = 2,
    kBodyCount = 3,
};

/**
 * One string's delay line, in samples. A power of two for the index mask; long enough for 11.7 Hz
 * at 48 kHz and 23 Hz at 96 kHz. 16 KB per voice, statically, because the callback may not allocate.
 */
constexpr int kStringLength = 4096;

constexpr int kBankModes = 8;

/** BODY_DECAY's span: a T60 of 20 ms at zero to 20 s at one, exponentially. */
constexpr float kMinBodyT60 = 0.02f;
constexpr float kBodyT60Ratio = 1000.0f;

/** BODY_TUNE's span about the centre, in octaves, for STRING. */
constexpr float kBodyTuneOctaves = 2.0f;

/** Once the contour has ended, a ringing voice retires below this, or after [kMaxRingSeconds]. */
constexpr float kRingFloor = 1.0e-4f;
constexpr float kMaxRingSeconds = 8.0f;

inline float bodyT60(float decay) { return kMinBodyT60 * powf(kBodyT60Ratio, clampUnit(decay)); }

/**
 * A voice's body: its settings, its state, and the arithmetic of both kinds.
 *
 * Every field belongs to the callback, like the rest of the voice.
 */
struct BodyVoice {
    uint8_t kind = kBodyNone;

    // ---- STRING (E7) ----
    float line[kStringLength] = {};
    int pos = 0;
    /** The read distance behind [pos], fractional, with the loop filter's own delay taken off. */
    float length = 2.0f;
    /** Loop gain per round trip, from the T60: below one at every frequency, DC included. */
    float gain = 0.0f;
    /** The loop's one-pole low-pass: [lpCoef] is the pole, [lpState] its memory. */
    float lpCoef = 0.0f;
    float lpState = 0.0f;
    /** Scales the excitation so a sustained drive does not pile up by 1/(1 - g). */
    float inGain = 1.0f;
    /**
     * A one-pole high-pass on what drives the string. A Walk or a map carries an offset, and a comb
     * passes DC at its full loop gain, so an undrained offset would build up by 1/(1 - g) — four
     * hundredfold at a long decay — and sit against the clip. Taken out before it enters the loop.
     */
    float dcPole = 0.9987f;
    float dcX1 = 0.0f;
    float dcY1 = 0.0f;

    // ---- BANK (E8) ----
    //
    // Coupled-form resonators — a rotation by the mode's frequency, scaled by its decay per sample —
    // rather than the direct form. Measured: a direct-form two-pole bank whose tune is modulated
    // retunes every 128 samples, and near DC its two states are almost equal, so each retune
    // reinterprets their difference as a large velocity and pumps energy in; it reached NaN in three
    // seconds. A rotation cannot: the state's length is multiplied by r < 1 whatever the angle does.
    float rc[kBankModes] = {};
    float rs[kBankModes] = {};
    float b0[kBankModes] = {};
    float ms[kBankModes] = {};
    float mc[kBankModes] = {};

    /**
     * STRING, tuned. [octaves] is the offset from the note (the dial and any modulation added),
     * [decay] and [damp] normalised.
     *
     * The loop low-pass delays the fundamental by a fraction of a sample, which would put every
     * string a few cents flat, so its exact phase delay at the fundamental is taken off the read
     * distance.
     *
     * Its *loss* is not put back. Dividing the loop gain by the low-pass's loss at the fundamental
     * was tried and is unsafe: the low-pass loses nothing at DC, so the loop gain there went to the
     * clamp and a driven string sat against the clip. So the T60 is the undamped decay, and DAMP
     * shortens high notes more than low ones — which is what a real string does.
     */
    void tuneString(float noteHz, int32_t sampleRate, float octaves, float decay, float damp) {
        const float sr = static_cast<float>(sampleRate > 0 ? sampleRate : 48000);
        float f = noteHz * exp2f(octaves);
        const float lo = sr / static_cast<float>(kStringLength - 4);
        if (!(f >= lo)) f = lo;
        if (f > sr * 0.45f) f = sr * 0.45f;
        const float period = sr / f;
        const float w = 2.0f * static_cast<float>(walk_limits::PI) * f / sr;
        const float a = clampUnit(damp) * 0.9f;
        const float lpDelay = atan2f(a * sinf(w), 1.0f - a * cosf(w)) / w;
        float len = period - lpDelay;
        if (len < 2.0f) len = 2.0f;
        if (len > static_cast<float>(kStringLength - 3)) len = static_cast<float>(kStringLength - 3);
        length = len;
        lpCoef = a;
        float g = powf(10.0f, -3.0f * period / (bodyT60(decay) * sr));
        if (!(g < 0.99995f)) g = 0.99995f;
        if (g < 0.0f) g = 0.0f;
        gain = g;
        // A comb driven by broadband input settles at 1 / (1 - g²) of its power; this puts that
        // back near unity, with a little makeup, so a long decay is not a thousandfold louder.
        inGain = 2.0f * sqrtf(1.0f - g * g);
        // About 20 Hz: below the lowest string the line can hold at 96 kHz.
        dcPole = 1.0f - 2.0f * static_cast<float>(walk_limits::PI) * 20.0f / sr;
    }

    float processString(float in) {
        float x = in - dcX1 + dcPole * dcY1;
        if (fabsf(x) < 1e-20f) x = 0.0f;
        dcX1 = in;
        dcY1 = x;
        float rp = static_cast<float>(pos) - length;
        if (rp < 0.0f) rp += static_cast<float>(kStringLength);
        const int i0 = static_cast<int>(rp);
        const float frac = rp - static_cast<float>(i0);
        const float a = line[i0 & (kStringLength - 1)];
        const float b = line[(i0 + 1) & (kStringLength - 1)];
        const float d = a + (b - a) * frac;
        lpState = d + (lpState - d) * lpCoef;
        float y = x * inGain + gain * lpState;
        if (fabsf(y) < 1e-20f) y = 0.0f;
        line[pos] = y;
        pos = (pos + 1) & (kStringLength - 1);
        return y;
    }

    /**
     * BANK, tuned from [walk]'s breakpoints (E8): the same list the waveform is drawn from, read as
     * a spectrum. For mode i, breakpoint `i * points / 8`: its value bends the mode's frequency by up
     * to half an octave and sets its amplitude, its duration scales the mode's ring time. Tune
     * stretches the series from harmonic (centre) toward compressed or bell-like; damp shortens the
     * high modes.
     *
     * Redone per chunk, not per sample, so a drifting list moves the resonances while they ring.
     */
    void tuneBank(const Walk &walk, float noteHz, int32_t sampleRate, float tune, float decay,
                  float damp) {
        const float sr = static_cast<float>(sampleRate > 0 ? sampleRate : 48000);
        const float stretch = exp2f((clampBipolar(tune * 2.0f - 1.0f)) * 1.0f);
        const float t60 = bodyT60(decay);
        const int points = walk.params().points;
        for (int i = 0; i < kBankModes; i++) {
            const int k = (i * points) / kBankModes;
            const float v = walk.valueAt(k);
            const float dur = static_cast<float>(static_cast<double>(walk.durationAt(k)) /
                                                 static_cast<double>(walk_limits::UNITS_PER_POINT));
            const float f = noteHz * powf(static_cast<float>(i + 1), stretch) * exp2f(v * 0.5f);
            if (!(f >= 20.0f) || f >= sr * 0.45f) {
                // Past the top, or below hearing: muted, not wrapped, and left to die away.
                b0[i] = 0.0f;
                continue;
            }
            const float ring = t60 * dur / (1.0f + clampUnit(damp) * 4.0f * static_cast<float>(i));
            float r = expf(-6.9077553f / (ring * sr));
            if (!(r < 0.99999f)) r = 0.99999f;
            const float w = 2.0f * static_cast<float>(walk_limits::PI) * f / sr;
            rc[i] = r * cosf(w);
            rs[i] = r * sinf(w);
            // Normalised the way the string is: a broadband drive settles near unit power whatever the
            // ring time. Normalising for a sinusoid at resonance instead — (1 - r) — was tried, and a
            // struck bank at a half-second ring came out 30 dB below a struck string.
            b0[i] = fabsf(v) * sqrtf(1.0f - r * r) * 2.0f;
        }
    }

    float processBank(float x) {
        float out = 0.0f;
        for (int i = 0; i < kBankModes; i++) {
            float s = rc[i] * ms[i] - rs[i] * mc[i] + b0[i] * x;
            float c = rs[i] * ms[i] + rc[i] * mc[i];
            if (fabsf(s) < 1e-20f) s = 0.0f;
            if (fabsf(c) < 1e-20f) c = 0.0f;
            ms[i] = s;
            mc[i] = c;
            out += s;
        }
        return out;
    }

    /** A fresh body for a new note: silent, and tuned by the caller. */
    void clear() {
        // Only what a string could have written since its last clear would need zeroing, but the
        // whole line is 16 KB and a strike is not per sample: simple beats clever here.
        std::memset(line, 0, sizeof line);
        pos = 0;
        lpState = 0.0f;
        dcX1 = 0.0f;
        dcY1 = 0.0f;
        for (int i = 0; i < kBankModes; i++) {
            ms[i] = 0.0f;
            mc[i] = 0.0f;
        }
    }

    float process(float x) {
        switch (kind) {
            case kBodyString:
                return processString(x);
            case kBodyBank:
                return processBank(x);
            default:
                return x;
        }
    }
};

} // namespace kollatz

#endif // KOLLATZ_BODIES_H
