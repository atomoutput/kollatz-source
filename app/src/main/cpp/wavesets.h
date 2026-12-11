// Streaming adaptations of CDP's waveset/shape processing ideas, written for Kollatz.
// No CDP source is included. Algorithm references and deliberate differences: docs/cdp8.md.
#ifndef KOLLATZ_WAVESETS_H
#define KOLLATZ_WAVESETS_H

#include <cmath>
#include <cstdint>

namespace kollatz {

// Append only: mirrored by data/WavesetMode.kt and saved as names in projects.
enum : uint8_t {
    kWavesetOff = 0,
    kWavesetPower = 1,
    kWavesetSquare = 2,
    kWavesetPulse = 3,
    kWavesetInvert = 4,
    kWavesetDivide = 5,
    kWavesetOmit = 6,
    kWavesetHarmonic = 7,
    kWavesetCount = 8,
};

struct WavesetVoice {
    uint8_t mode = kWavesetOff;
    int sign = 0;
    int firstSign = 0;
    uint32_t half = 0;
    uint32_t age = 0;
    int group = 2;
    int latchedGroup = 2;
    int pulseSamples = 1;
    int harmonic = 3;
    float harmonicFraction = 0.0f;
    float exponent = 1.0f;
    float threshold = 1.0f;
    float reference = 1.0f;
    float cachedAmount = -1.0f;
    int sampleRate = 48000;

    void strike(uint8_t kind, int rate) {
        *this = WavesetVoice{};
        mode = kind < kWavesetCount ? kind : static_cast<uint8_t>(kWavesetOff);
        sampleRate = rate > 0 ? rate : 48000;
    }

    static float unit(float x) {
        return !std::isfinite(x) ? 0.0f : (x < 0.0f ? 0.0f : (x > 1.0f ? 1.0f : x));
    }

    void configure(float amount) {
        amount = unit(amount);
        if (amount == cachedAmount) return;
        cachedAmount = amount;
        group = 2 + static_cast<int>(amount * 6.0f); // 2..8
        if (mode == kWavesetPower) exponent = exp2f((amount - 0.5f) * 6.0f);
        threshold = 1.0f - amount;
        reference = 0.05f + 0.95f * amount;
        pulseSamples = static_cast<int>(std::lround((0.00002f + 0.00198f * amount) * sampleRate));
        if (pulseSamples < 1) pulseSamples = 1;
        const float order = amount * 7.0f;
        const int whole = static_cast<int>(order);
        harmonic = 3 + 2 * whole;
        harmonicFraction = order - whole;
    }

    // Odd Chebyshev polynomials: T_n(cos(t)) = cos(n*t). Odd orders keep silence at zero.
    static float oddHarmonic(float x, int order) {
        float a = 1.0f, b = x;
        for (int n = 2; n <= order; ++n) {
            const float c = 2.0f * x * b - a;
            a = b;
            b = c;
        }
        return b;
    }

    float next(float input, float amount, float mix) {
        if (mode == kWavesetOff) return input; // Bit-exact legacy path, including values beyond ±1.
        if (!std::isfinite(input)) return 0.0f;
        configure(amount);
        const float x = input < -1.0f ? -1.0f : (input > 1.0f ? 1.0f : input);
        // Zeros belong to neither sign: silence/zero plateaus must not manufacture crossings.
        const int nextSign = x > 0.0f ? 1 : (x < 0.0f ? -1 : 0);
        if (sign == 0) latchedGroup = group;
        if (nextSign != 0 && nextSign != sign) {
            if (sign != 0) ++half;
            else firstSign = nextSign;
            sign = nextSign;
            age = 0;
            // A divisor changes only at the end of a complete group, avoiding phase jumps.
            if (half >= static_cast<uint32_t>(2 * latchedGroup)) {
                half = 0;
                latchedGroup = group;
            }
        }
        float wet = x;
        const float magnitude = fabsf(x);
        switch (mode) {
            case kWavesetPower:
                wet = exponent == 1.0f ? x : copysignf(powf(magnitude, exponent), x);
                break;
            case kWavesetSquare:
                wet = threshold > 0.00001f ? x / threshold : static_cast<float>(nextSign);
                wet = wet < -1.0f ? -1.0f : (wet > 1.0f ? 1.0f : wet);
                break;
            case kWavesetPulse:
                wet = age < static_cast<uint32_t>(pulseSamples)
                    ? static_cast<float>(nextSign) * (1.0f - static_cast<float>(age) / pulseSamples)
                    : 0.0f;
                break;
            case kWavesetInvert:
                wet = nextSign == 0 ? 0.0f : copysignf(fmaxf(0.0f, reference - magnitude), x);
                break;
            case kWavesetDivide:
                wet = magnitude * static_cast<float>(firstSign) *
                    (half < static_cast<uint32_t>(latchedGroup) ? 1.0f : -1.0f);
                break;
            case kWavesetOmit:
                wet = half < 2 ? x : 0.0f;
                break;
            case kWavesetHarmonic: {
                const float a = oddHarmonic(x, harmonic);
                wet = harmonicFraction == 0.0f ? a :
                    a + (oddHarmonic(x, harmonic + 2) - a) * harmonicFraction;
                break;
            }
            default: break;
        }
        if (age < UINT32_MAX) ++age;
        mix = unit(mix);
        // Still follow crossings while dry so modulation of mix does not restart the pattern.
        if (mix == 0.0f) return input;
        return input + (wet - input) * mix;
    }
};

} // namespace kollatz
#endif
