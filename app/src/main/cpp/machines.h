// The drum machines: whole percussion voices a part can play in place of its source and contour.
//
// docs/drum-machines.md is the plan; this is the arithmetic. Like sources.h and bodies.h, nothing
// here includes AAudio or JNI, so src/test/cpp compiles it for the host and asserts on it.
//
// Three families, each one method of making a drum:
//
//   FM      two sine operators, the modulator fed back on itself, with a pitch ramp and separate
//           amplitude and modulation envelopes. Written for this engine from the method.
//   ANALOG  oscillators and filtered noise, the way a transistor drum machine makes its voices.
//           Nine are carried over from the independent float models in the author's Makinas
//           project (AnalogDrums), adapted to any sample rate; the kick is new.
//   MODAL   struck resonator banks: membranes, bars, plates and grains. Carried over from the
//           author's Makinas PhysicalDrums models, adapted the same way.
//
// None of it is the Machinedrum firmware's arithmetic. Makinas also contains ports of that
// firmware's DSP routines, its measured coefficient curves and assets extracted from a firmware
// image; nothing from those is here, by decision (docs/drum-machines.md M1).
//
// Every machine takes eight controls, normalised 0..1, and the engine owns every curve, as it does
// for the Walk (D6). Slot 0 is always the pitch, or what stands for pitch on an unpitched machine,
// and slot 1 is always how long it lasts. That is what lets a per-step lock that changes the
// machine keep its pitch and decay locks meaning the same thing (M4).

#ifndef KOLLATZ_MACHINES_H
#define KOLLATZ_MACHINES_H

#include <cmath>
#include <cstdint>

#include "kotlin_random.h"
#include "walk.h"

namespace kollatz {

/**
 * Which machine a part plays. **Mirrors `data/DrumMachine.kt`**, and `EngineParamMirrorTest` asserts
 * it, because the value crosses JNI and a CC as a plain number.
 *
 * The order is also CC 115's sweep, and the sweep is divided into [kMachineZones] zones rather than
 * [kMachineBuilt], so that adding a machine later does not move every saved lock and every mod lane
 * aimed at this control onto a different machine. A zone with nothing built in it is NONE (M3).
 */
enum : uint8_t {
    kMachineNone = 0,
    kMachineFmKick = 1,
    kMachineFmSnare = 2,
    kMachineFmTom = 3,
    kMachineFmClap = 4,
    kMachineFmRim = 5,
    kMachineFmBell = 6,
    kMachineFmHat = 7,
    kMachineFmCymbal = 8,
    kMachineAnalogKick = 9,
    kMachineAnalogSnare = 10,
    kMachineAnalogClap = 11,
    kMachineAnalogRim = 12,
    kMachineAnalogBell = 13,
    kMachineAnalogClosedHat = 14,
    kMachineAnalogOpenHat = 15,
    kMachineAnalogCymbal = 16,
    kMachineAnalogShaker = 17,
    kMachineAnalogClave = 18,
    kMachineModalKick = 19,
    kMachineModalSnare = 20,
    kMachineModalTom = 21,
    kMachineModalBar = 22,
    kMachineModalShaker = 23,
    kMachineModalRim = 24,
    kMachineModalRide = 25,
    kMachineModalCrash = 26,
    kMachineModalHat = 27,
    kMachineBuilt = 28,
    kMachineZones = 32,
};

constexpr int kMachineParams = 8;

/** A machine has finished when its output has stayed below this: -80 dB, the body's floor too. */
constexpr float kMachineFloor = 1.0e-4f;

/**
 * The longest a hit may last, then a 50 ms fade: a body's ring ceiling, for a machine. Every decay
 * control can be turned up to where a hit outlasts a phrase, and that is allowed; this only stops a
 * plate struck at its longest from holding a voice for a minute.
 */
constexpr float kMachineMaxSeconds = 30.0f;
constexpr float kMachineCapFadeSeconds = 0.05f;

/**
 * The pitch a note leaves a machine at, in PITCH mode: C2, the note a new track plays. So an
 * untouched track sounds the machine as dialled, and the roll plays it in semitones from there (M5).
 */
constexpr float kMachineReferenceHz = 65.406391f;

/** How far one hit's variation may carry a control from where it is set, either way (M6). */
constexpr float kMachineVaryLimit = 0.5f;

/** A step of value drift is this much of a timbre control per hit, at full drift. */
constexpr float kMachineVaryScale = 0.25f;

/** And duration drift this much of the pitch control: pitch is heard far more finely. */
constexpr float kMachinePitchVaryScale = 0.08f;

inline bool isBuiltMachine(uint8_t m) { return m > kMachineNone && m < kMachineBuilt; }
inline bool isFmMachine(uint8_t m) { return m >= kMachineFmKick && m <= kMachineFmCymbal; }
inline bool isAnalogMachine(uint8_t m) { return m >= kMachineAnalogKick && m <= kMachineAnalogClave; }
inline bool isModalMachine(uint8_t m) { return m >= kMachineModalKick && m <= kMachineModalHat; }

/** The control the M-TONE modulation destination moves: each machine's most characterful one. */
inline int machineToneSlot(uint8_t m) {
    if (isFmMachine(m)) return 4;  // the modulation index, on every FM machine
    switch (m) {
        case kMachineAnalogKick: return 7;        // drive
        case kMachineAnalogSnare: return 5;       // tone
        case kMachineAnalogClap: return 5;        // rich
        case kMachineAnalogRim: return 2;         // dist
        case kMachineAnalogBell: return 4;        // tone
        case kMachineAnalogClosedHat:
        case kMachineAnalogOpenHat: return 4;     // lpf
        case kMachineAnalogCymbal: return 3;      // top
        case kMachineAnalogShaker: return 5;      // rattle
        case kMachineAnalogClave: return 3;       // enhance
        default: return 2;                        // every modal machine: how hard it is struck
    }
}

/** How many controls a machine has beside its pitch, its decay and its tone slot. */
constexpr int kMachineOthers = 5;

/**
 * The slot the [k]th of a machine's other controls is (0 to 4): slots 2 to 7 in order, skipping the
 * tone slot, which has a destination of its own. **Mirrors `DrumMachine.otherSlots`.**
 */
inline int machineOtherSlot(uint8_t m, int k) {
    if (k < 0) k = 0;
    if (k >= kMachineOthers) k = kMachineOthers - 1;
    const int slot = 2 + k;
    return slot >= machineToneSlot(m) ? slot + 1 : slot;
}

/**
 * Where a machine's eight controls start when it is chosen on the panel. **Mirrors
 * `DrumMachine.defaults`**; the mirror test reads these lines. A CC or a lock that changes the
 * machine leaves the controls where they are, so these are only ever the panel's (M4).
 */
// clang-format off
constexpr float kMachineDefaults[kMachineBuilt][kMachineParams] = {
    {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f},          // kMachineNone
    {0.35f, 0.45f, 0.45f, 0.35f, 0.3f, 0.25f, 0.3f, 0.15f},    // kMachineFmKick
    {0.4f, 0.35f, 0.65f, 0.45f, 0.35f, 0.45f, 0.3f, 0.55f},    // kMachineFmSnare
    {0.35f, 0.5f, 0.3f, 0.4f, 0.25f, 0.25f, 0.35f, 0.25f},     // kMachineFmTom
    {0.5f, 0.4f, 0.55f, 0.4f, 0.6f, 0.6f, 0.6f, 0.55f},        // kMachineFmClap
    {0.5f, 0.25f, 0.45f, 0.5f, 0.5f, 0.5f, 0.3f, 0.4f},        // kMachineFmRim
    {0.5f, 0.4f, 0.5f, 0.55f, 0.2f, 0.3f, 0.4f, 0.1f},         // kMachineFmBell
    {0.55f, 0.2f, 0.0f, 0.5f, 0.7f, 0.6f, 0.5f, 0.5f},         // kMachineFmHat
    {0.45f, 0.4f, 0.5f, 0.5f, 0.7f, 0.55f, 0.6f, 0.6f},        // kMachineFmCymbal
    {0.4f, 0.5f, 0.5f, 0.35f, 0.1f, 0.3f, 0.0f, 0.2f},         // kMachineAnalogKick
    {0.5f, 0.45f, 0.3f, 0.5f, 0.5f, 0.5f, 0.5f, 0.0f},         // kMachineAnalogSnare
    {0.5f, 0.25f, 0.5f, 0.5f, 0.9f, 0.5f, 0.35f, 0.5f},        // kMachineAnalogClap
    {0.5f, 0.25f, 0.0f, 0.42f, 0.5f, 0.5f, 0.5f, 0.5f},        // kMachineAnalogRim
    {0.5f, 0.5f, 0.5f, 0.0f, 0.5f, 0.5f, 0.5f, 0.5f},          // kMachineAnalogBell
    {0.5f, 0.25f, 0.25f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f},        // kMachineAnalogClosedHat
    {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f},          // kMachineAnalogOpenHat
    {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f},          // kMachineAnalogCymbal
    {0.5f, 0.25f, 0.25f, 0.0f, 0.0f, 0.5f, 0.5f, 0.5f},        // kMachineAnalogShaker
    {0.5f, 0.25f, 0.5f, 0.3f, 0.5f, 0.2f, 0.5f, 0.5f},         // kMachineAnalogClave
    {0.3f, 0.45f, 1.0f, 0.75f, 0.25f, 0.95f, 0.5f, 0.5f},      // kMachineModalKick
    {0.5f, 0.5f, 0.5f, 0.15f, 0.0f, 0.8f, 0.75f, 0.5f},        // kMachineModalSnare
    {0.4f, 0.45f, 0.9f, 0.6f, 0.7f, 0.6f, 0.5f, 0.5f},         // kMachineModalTom
    {0.5f, 0.5f, 0.8f, 0.0f, 0.5f, 0.5f, 0.5f, 0.5f},          // kMachineModalBar
    {0.25f, 0.1f, 0.78f, 0.57f, 0.5f, 0.5f, 0.5f, 0.5f},       // kMachineModalShaker
    {0.75f, 0.4f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f},         // kMachineModalRim
    {0.5f, 0.55f, 0.75f, 0.25f, 1.0f, 1.0f, 0.5f, 1.0f},       // kMachineModalRide
    {0.55f, 0.55f, 0.8f, 0.4f, 1.0f, 0.6f, 0.6f, 1.0f},        // kMachineModalCrash
    {0.5f, 0.3f, 0.75f, 0.25f, 1.0f, 1.0f, 0.5f, 1.0f},        // kMachineModalHat
};
// clang-format on

inline float machineDefault(uint8_t m, int slot) {
    return kMachineDefaults[isBuiltMachine(m) ? m : 0][slot & (kMachineParams - 1)];
}

/**
 * Each machine's output gain, measured: one hit at its defaults peaks between about 0.6 and 1.0, so
 * choosing a machine does not jump the part's level by twenty decibels. The models came from three
 * places with three ideas of full scale; this is where they are made to agree.
 */
constexpr float kMachineGain[kMachineBuilt] = {
    1.0f,                                                   // none
    1.0f, 0.65f, 0.9f, 1.0f, 0.6f, 0.8f, 0.5f, 0.45f,      // fm
    1.0f, 1.5f, 2.2f, 1.3f, 1.3f, 3.5f, 3.5f, 1.7f, 1.8f, 1.4f,  // analog
    0.3f, 7.0f, 0.45f, 6.5f, 0.17f, 7.0f, 2.8f, 1.9f, 1.3f,  // modal
};

/**
 * Transparent below full scale, and never past four above it: the ceiling every voice keeps. A
 * machine at the corners of its controls (a modal plate struck at the hardest, rung for the
 * longest) can sum a dozen resonances, and saturating there is an instrument; wrapping is not.
 */
inline float machineCeiling(float x) {
    const float a = fabsf(x);
    if (a <= 1.0f) return x;
    const float over = a - 1.0f;
    const float y = 1.0f + over / (1.0f + over / 3.0f);
    return x < 0.0f ? -y : y;
}

namespace machine_detail {

constexpr float kTwoPi = 6.28318530717958647692f;
constexpr int kSineSize = 2048;

/**
 * One cycle of sine, with a guard point, made once. A function-local static with a constructor, so
 * it lives in .bss rather than shipping 8 KB of numbers in the APK (the lesson from `Space`), and
 * `VoicePool`'s constructor touches it so the first note does not pay for building it.
 */
struct SineTable {
    float v[kSineSize + 1];
    SineTable() {
        for (int i = 0; i <= kSineSize; i++) {
            v[i] = sinf(kTwoPi * static_cast<float>(i) / static_cast<float>(kSineSize));
        }
    }
};

inline const SineTable &sineTable() {
    static const SineTable table;
    return table;
}

/** sin(2π·cycles), for any real [cycles]: a table read, linearly interpolated (under -110 dB). */
inline float sine(float cycles) {
    const float x = cycles - floorf(cycles);
    const float at = x * static_cast<float>(kSineSize);
    int i = static_cast<int>(at);
    if (i >= kSineSize) i = kSineSize - 1;
    if (i < 0) i = 0;
    const float f = at - static_cast<float>(i);
    const float *v = sineTable().v;
    return v[i] + (v[i + 1] - v[i]) * f;
}

/** White noise in [-1, 1) from a 32-bit xorshift: each machine carries its own state. */
inline float noise(uint32_t &s) {
    s ^= s << 13;
    s ^= s >> 17;
    s ^= s << 5;
    return static_cast<float>(static_cast<int32_t>(s)) * (1.0f / 2147483648.0f);
}

/** A normalised control onto [lo, hi], exponentially: the shape every time and frequency takes. */
inline float span(float v, float lo, float hi) { return lo * powf(hi / lo, clampUnit(v)); }

/** The per-sample multiplier that falls by 1/e in [seconds]. */
inline float decayOver(float seconds, int32_t rate) {
    const float s = seconds > 1.0e-5f ? seconds : 1.0e-5f;
    return expf(-1.0f / (s * static_cast<float>(rate)));
}

/** A one-pole's coefficient for `y += a * (x - y)` at [hz]: the topology Makinas' models use. */
inline float pole(float hz, int32_t rate) {
    const float top = 0.45f * static_cast<float>(rate);
    const float f = hz < 5.0f ? 5.0f : (hz > top ? top : hz);
    const float x = kTwoPi * f / static_cast<float>(rate);
    return x / (1.0f + x);
}

inline float flush(float v) { return fabsf(v) < 1.0e-20f ? 0.0f : v; }

inline float clampTo(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

/**
 * A state-variable filter in the trapezoidal form (Zavalishin, Simper): stable under a cutoff that
 * moves every few samples, which a modulated machine asks of it. Tuning costs a `tan`, so it happens
 * in `configure`, never per sample.
 */
struct Svf {
    float k = 1.0f, a1 = 0.0f, a2 = 0.0f, a3 = 0.0f;
    float ic1 = 0.0f, ic2 = 0.0f;
    float low = 0.0f, band = 0.0f, high = 0.0f;

    void tune(float hz, float q, int32_t rate) {
        const float top = 0.45f * static_cast<float>(rate);
        const float f = hz < 10.0f ? 10.0f : (hz > top ? top : hz);
        const float g = tanf(3.14159265f * f / static_cast<float>(rate));
        k = 1.0f / (q > 0.1f ? q : 0.1f);
        a1 = 1.0f / (1.0f + g * (g + k));
        a2 = g * a1;
        a3 = g * a2;
    }

    void clear() { ic1 = ic2 = 0.0f; }

    void process(float x) {
        const float v3 = x - ic2;
        const float v1 = a1 * ic1 + a2 * v3;
        const float v2 = ic2 + a2 * ic1 + a3 * v3;
        ic1 = flush(2.0f * v1 - ic1);
        ic2 = flush(2.0f * v2 - ic2);
        low = v2;
        band = v1;
        high = x - k * v1 - v2;
    }
};

} // namespace machine_detail

/**
 * One machine, sounding. Every field belongs to the audio callback, like the rest of a voice.
 *
 * [configure] writes coefficients only and never touches running state, so it can be called on a
 * sounding hit: a LIVE control, or the mod bus every eight samples, moves the hit rather than
 * restarting it. [trigger] is the strike; calling it again on a sounding hit re-excites it, which
 * is what Walk C's strikes do.
 *
 * One struct for all three families rather than a union per family: about a kilobyte, beside a voice
 * that already carries a string's delay line, and a voice is copied whole when it is stolen.
 */
struct MachineVoice {
    uint8_t kind = kMachineNone;
    int32_t rate = 48000;
    float p[kMachineParams] = {};
    float pitchMul = 1.0f;

    // --- running state ---------------------------------------------------------------------
    float phase[8] = {};
    float hist[4] = {};
    float env = 0.0f;   // amplitude
    float env2 = 0.0f;  // a second envelope: noise, a fast attack, a room, a wire
    float env3 = 0.0f;  // the pitch ramp or bend, or a click
    float modEnv = 0.0f;
    float fbMemory = 0.0f;
    float follow = 0.0f;
    uint32_t seed = 0x6d2b79f5u;
    uint32_t age = 0;
    uint32_t capFrames = 0xffffffffu;
    float capFade = 1.0f;
    float capFadeStep = 0.0f;
    int burstsLeft = 0;
    int32_t burstTimer = 0;
    bool active = false;
    machine_detail::Svf svf;

    // --- coefficients, from configure --------------------------------------------------------
    float inc = 0.0f;        // the main oscillator's increment, cycles per sample
    float ratio = 1.0f;      // modulator to carrier
    float index = 0.0f;      // phase-modulation depth, in cycles
    float feedback = 0.0f;   // the modulator's own output into its phase, in cycles
    float envCoef = 0.0f;
    float env2Coef = 0.0f;
    float env3Coef = 0.0f;
    float modCoef = 0.0f;
    float rampMul = 0.0f;    // how far above the pitch a ramp starts, as a multiplier less one
    float level2 = 0.0f;     // the second layer's level: noise, body, snap
    float ratio2 = 1.0f;     // a second carrier, or a second oscillator's ratio
    float lowCoef = 0.0f, highCoef = 0.0f, roomCoef = 0.0f;
    float drive = 0.0f;
    float tremInc = 0.0f;
    int32_t holdFrames = 0;
    int32_t burstFrames = 1;
    int burstCount = 1;
    float followCoef = 0.999f;

    // --- the modal machines ----------------------------------------------------------------
    struct Mode {
        float cross = 0.0f, radius2 = 0.0f, gain = 0.0f, y1 = 0.0f, y2 = 0.0f;
    };
    Mode modes[12];
    int modeCount = 0;
    float q[kMachineParams] = {};  // the controls in the order the modal models were written in
    float modalPitch = 100.0f, decaySeconds = 0.1f;
    float excitation = 0.0f, excitationLow = 0.0f, excitationPole = 0.5f;
    float wire = 0.0f, wirePole = 0.99f, wireLow = 0.0f, wireLowCoef = 0.12f;
    float body = 0.0f, bodyPole = 0.99f, tension = 0.0f, tensionPole = 0.99f;
    float collision = 0.0f, collisionPole = 0.99f, chokeCoef = 0.992f, rateScale = 1.0f;
    uint32_t excitationLength = 32;
    uint32_t chokeFrame = 0xffffffffu;

    /** What kind of machine this is. Clears every memory: a new kind is a new instrument. */
    void select(uint8_t m, int32_t sampleRate) {
        *this = MachineVoice{};
        kind = isBuiltMachine(m) ? m : static_cast<uint8_t>(kMachineNone);
        rate = sampleRate > 0 ? sampleRate : 48000;
        seed = 0x6d2b79f5u + static_cast<uint32_t>(kind) * 65537u;
        followCoef = machine_detail::decayOver(0.02f, rate);
        capFrames = static_cast<uint32_t>(kMachineMaxSeconds * static_cast<float>(rate));
        capFadeStep = 1.0f / (kMachineCapFadeSeconds * static_cast<float>(rate));
    }

    /** Take [params] (normalised, eight) and a pitch multiplier. Coefficients only (see above). */
    void configure(const float *params, float pitch) {
        for (int i = 0; i < kMachineParams; i++) p[i] = clampUnit(params[i]);
        pitchMul = machine_detail::clampTo(std::isfinite(pitch) ? pitch : 1.0f, 1.0f / 16.0f, 16.0f);
        if (isFmMachine(kind)) {
            configureFm();
        } else if (isAnalogMachine(kind)) {
            configureAnalog();
        } else if (isModalMachine(kind)) {
            configureModal();
        }
    }

    /** Strike. On a sounding hit this re-excites it: envelopes up, the ramp from the top again. */
    void trigger() {
        if (kind == kMachineNone) return;
        age = 0;
        active = true;
        follow = 1.0f;
        capFade = 1.0f;
        if (isFmMachine(kind)) {
            triggerFm();
        } else if (isAnalogMachine(kind)) {
            triggerAnalog();
        } else {
            triggerModal();
        }
    }

    /** Whether the hit has finished: nothing still to come, and silence since. */
    bool done() const { return !active; }

    /** One sample. Zero once [done]. */
    float next() {
        if (!active) return 0.0f;
        float out;
        if (isFmMachine(kind)) {
            out = nextFm();
        } else if (isAnalogMachine(kind)) {
            out = nextAnalog();
        } else {
            out = nextModal();
        }
        out = std::isfinite(out) ? machineCeiling(out * kMachineGain[kind]) : 0.0f;
        if (age >= capFrames) {
            capFade -= capFadeStep;
            if (capFade <= 0.0f) {
                active = false;
                return 0.0f;
            }
            out *= capFade;
        }
        const float a = fabsf(out);
        follow = a > follow ? a : follow * followCoef;
        if (age < 0x7fffffffu) age++;
        // Five milliseconds before anything may end, so a hit that starts quietly is not retired
        // before it is heard; then nothing pending and silence since.
        if (age > static_cast<uint32_t>(rate / 200) && follow < kMachineFloor && !pending()) {
            active = false;
        }
        return out;
    }

private:
    /** Something is still to come that the output does not show yet: a clap, an attack, a grain. */
    bool pending() const {
        switch (kind) {
            case kMachineFmClap:
            case kMachineAnalogClap:
                return burstsLeft > 0;
            case kMachineAnalogKick:
                return static_cast<int32_t>(age) < holdFrames;
            case kMachineAnalogShaker:
                return static_cast<int32_t>(age) < holdFrames + burstFrames;
            case kMachineModalShaker:
            case kMachineModalHat:
                return body > 0.01f;
            default:
                return isModalMachine(kind) && age <= excitationLength;
        }
    }

    // =========================================================================================
    // FM: two operators. The modulator is fed back into its own phase; the carrier's phase is
    // pushed by the modulator, scaled by an envelope of its own. A ramp starts the pitch high.
    // =========================================================================================

    void configureFm() {
        using namespace machine_detail;
        float hz = 100.0f;
        rampMul = 0.0f;
        env3Coef = decayOver(0.01f, rate);
        switch (kind) {
            case kMachineFmKick:
                hz = span(p[0], 28.0f, 140.0f);
                envCoef = decayOver(span(p[1], 0.04f, 2.0f), rate);
                rampMul = exp2f(p[2] * 5.0f) - 1.0f;
                env3Coef = decayOver(span(p[3], 0.002f, 0.2f), rate);
                index = p[4] * p[4] * 1.5f;
                ratio = span(p[5], 0.5f, 8.0f);
                modCoef = decayOver(span(p[6], 0.005f, 1.0f), rate);
                feedback = p[7] * 0.6f;
                break;
            case kMachineFmSnare:
                hz = span(p[0], 90.0f, 450.0f);
                envCoef = decayOver(span(p[1], 0.03f, 1.0f), rate);
                level2 = p[2];
                env2Coef = decayOver(span(p[3], 0.01f, 1.0f), rate);
                index = p[4] * p[4] * 1.5f;
                ratio = span(p[5], 0.5f, 8.0f);
                modCoef = decayOver(span(p[6], 0.005f, 0.5f), rate);
                svf.tune(span(p[7], 300.0f, 9000.0f) * pitchMul, 0.7f, rate);
                rampMul = 0.6f;
                env3Coef = decayOver(0.012f, rate);
                break;
            case kMachineFmTom:
                hz = span(p[0], 50.0f, 500.0f);
                envCoef = decayOver(span(p[1], 0.04f, 2.5f), rate);
                rampMul = exp2f(p[2] * 3.0f) - 1.0f;
                env3Coef = decayOver(span(p[3], 0.003f, 0.3f), rate);
                index = p[4] * p[4] * 1.2f;
                ratio = span(p[5], 0.5f, 8.0f);
                modCoef = decayOver(span(p[6], 0.005f, 1.0f), rate);
                level2 = p[7];
                env2Coef = decayOver(0.002f, rate);
                break;
            case kMachineFmClap:
                hz = span(p[0], 150.0f, 2500.0f);
                env2Coef = decayOver(span(p[1], 0.04f, 1.2f), rate);
                burstCount = 1 + static_cast<int>(p[2] * 5.99f);
                burstFrames = static_cast<int32_t>(span(p[3], 0.004f, 0.03f) * static_cast<float>(rate));
                if (burstFrames < 1) burstFrames = 1;
                index = p[4] * p[4] * 2.0f;
                ratio = span(p[5], 1.0f, 12.0f);
                level2 = p[6];
                svf.tune(span(p[7], 400.0f, 6000.0f) * pitchMul, 1.2f, rate);
                envCoef = decayOver(0.006f, rate);
                modCoef = 1.0f;
                break;
            case kMachineFmRim:
                hz = span(p[0], 200.0f, 2000.0f);
                envCoef = decayOver(span(p[1], 0.005f, 0.3f), rate);
                index = p[2] * p[2] * 1.5f;
                ratio = span(p[3], 0.5f, 8.0f);
                level2 = p[4];
                ratio2 = span(p[5], 0.25f, 1.0f);
                env2Coef = decayOver(span(p[6], 0.005f, 0.4f), rate);
                lowCoef = pole(span(p[7], 60.0f, 5000.0f) * pitchMul, rate);
                modCoef = decayOver(0.03f, rate);
                break;
            case kMachineFmBell:
                hz = span(p[0], 300.0f, 1500.0f);
                envCoef = decayOver(span(p[1], 0.03f, 2.0f), rate);
                level2 = p[2];
                env2Coef = decayOver(0.015f, rate);
                ratio2 = span(p[3], 1.2f, 1.8f);
                index = p[4] * p[4];
                ratio = span(p[5], 0.5f, 6.0f);
                modCoef = decayOver(span(p[6], 0.005f, 1.0f), rate);
                feedback = p[7] * 0.5f;
                break;
            case kMachineFmHat:
                hz = span(p[0], 800.0f, 9000.0f);
                envCoef = decayOver(span(p[1], 0.01f, 1.5f), rate);
                level2 = p[2];
                tremInc = span(p[3], 2.0f, 80.0f) / static_cast<float>(rate);
                index = p[4] * p[4] * 2.0f;
                ratio = span(p[5], 1.1f, 9.0f);
                modCoef = decayOver(span(p[6], 0.005f, 1.5f), rate);
                feedback = p[7] * 0.8f;
                svf.tune(3500.0f * pitchMul, 0.7f, rate);
                break;
            case kMachineFmCymbal:
            default:
                hz = span(p[0], 300.0f, 3000.0f);
                envCoef = decayOver(span(p[1], 0.1f, 6.0f), rate);
                feedback = p[2] * 0.9f;
                svf.tune(span(p[3], 800.0f, 10000.0f) * pitchMul, 0.7f, rate);
                index = p[4] * p[4] * 2.5f;
                ratio = span(p[5], 1.1f, 9.0f);
                modCoef = decayOver(span(p[6], 0.02f, 4.0f), rate);
                level2 = p[7];
                break;
        }
        inc = machine_detail::clampTo(hz * pitchMul / static_cast<float>(rate), 0.0f, 0.45f);
    }

    void triggerFm() {
        env = 1.0f;
        modEnv = 1.0f;
        env3 = 1.0f;
        // From a zero crossing, so a struck kick starts with its full first cycle: retriggered at
        // audio rate by Walk C, that restart is the buzz the horizon is heard as.
        phase[0] = 0.0f;
        phase[1] = 0.0f;
        switch (kind) {
            case kMachineFmSnare:
            case kMachineFmRim:
            case kMachineFmBell:
                env2 = 1.0f;
                break;
            case kMachineFmTom:
                env2 = 1.0f;
                break;
            case kMachineFmClap:
                env = 1.0f;
                env2 = 0.0f;
                burstsLeft = burstCount - 1;
                burstTimer = burstFrames;
                if (burstsLeft == 0) env2 = 0.8f;
                break;
            default:
                break;
        }
    }

    /** The pair: modulator with feedback, then the carrier pushed by it. Advances phases 0 and 1. */
    float pair(float carrierInc, float depth) {
        using machine_detail::sine;
        phase[1] += carrierInc * ratio;
        phase[1] -= floorf(phase[1]);
        const float m = sine(phase[1] + feedback * fbMemory);
        fbMemory = m;
        phase[0] += carrierInc;
        phase[0] -= floorf(phase[0]);
        return sine(phase[0] + depth * m);
    }

    float nextFm() {
        using namespace machine_detail;
        env3 *= env3Coef;
        const float carrier = inc * (1.0f + rampMul * env3);
        float out = 0.0f;
        switch (kind) {
            case kMachineFmKick:
            case kMachineFmTom: {
                out = pair(carrier, index * modEnv) * env;
                if (kind == kMachineFmTom && level2 > 0.0f) {
                    out += noise(seed) * env2 * level2 * 0.6f;
                    env2 *= env2Coef;
                }
                break;
            }
            case kMachineFmSnare: {
                const float tone = pair(carrier, index * modEnv) * env;
                svf.process(noise(seed));
                out = tone * (1.0f - 0.4f * level2) + svf.high * env2 * level2 * 0.9f;
                env2 *= env2Coef;
                break;
            }
            case kMachineFmClap: {
                if (burstsLeft > 0 && --burstTimer <= 0) {
                    env = 1.0f;
                    burstsLeft--;
                    burstTimer = burstFrames;
                    if (burstsLeft == 0) env2 = 0.8f;
                }
                const float source = pair(inc, index) * (1.0f - level2) + noise(seed) * level2;
                svf.process(source);
                out = svf.band * svf.k * (env + env2) * 1.4f;
                env2 *= env2Coef;
                break;
            }
            case kMachineFmRim: {
                const float click = pair(carrier, index * modEnv) * env;
                phase[3] += inc * ratio2 * 1.5f;
                phase[3] -= floorf(phase[3]);
                phase[2] += inc * ratio2;
                phase[2] -= floorf(phase[2]);
                const float bodyTone = sine(phase[2] + 0.5f * sine(phase[3])) * env2 * level2;
                const float x = click + bodyTone;
                hist[0] += lowCoef * (x - hist[0]);
                out = (x - hist[0]) * 1.2f;
                env2 *= env2Coef;
                break;
            }
            case kMachineFmBell: {
                phase[1] += inc * ratio;
                phase[1] -= floorf(phase[1]);
                const float m = sine(phase[1] + feedback * fbMemory) * index * modEnv;
                fbMemory = m;
                phase[0] += inc;
                phase[0] -= floorf(phase[0]);
                phase[2] += inc * ratio2;
                phase[2] -= floorf(phase[2]);
                const float tone = 0.5f * (sine(phase[0] + m) + sine(phase[2] + m));
                out = tone * (env * (1.0f - 0.6f * level2) + env2 * level2);
                env2 *= env2Coef;
                break;
            }
            case kMachineFmHat: {
                const float tone = pair(inc, index * modEnv);
                svf.process(tone);
                phase[4] += tremInc;
                phase[4] -= floorf(phase[4]);
                const float trem = 1.0f - level2 * 0.5f * (1.0f + sine(phase[4]));
                out = svf.high * env * trem * 1.3f;
                break;
            }
            case kMachineFmCymbal:
            default: {
                phase[1] += inc * ratio;
                phase[1] -= floorf(phase[1]);
                const float m = sine(phase[1] + feedback * fbMemory) * index * modEnv;
                fbMemory = m;
                // Four carriers on one modulator, at a cymbal's inharmonic ratios; phase 1 is the
                // modulator's, so the carriers take 0, 2, 3 and 4.
                static constexpr float kPartials[4] = {1.0f, 1.47f, 1.97f, 2.63f};
                static constexpr int kSlot[4] = {0, 2, 3, 4};
                float sum = 0.0f;
                for (int k = 0; k < 4; k++) {
                    float &ph = phase[kSlot[k]];
                    ph += inc * kPartials[k];
                    ph -= floorf(ph);
                    sum += sine(ph + m) * (k == 0 ? 1.0f : level2);
                }
                svf.process(sum / (1.0f + 3.0f * level2));
                out = svf.high * env * 1.4f;
                break;
            }
        }
        env *= envCoef;
        modEnv *= modCoef;
        env = flush(env);
        env2 = flush(env2);
        env3 = flush(env3);
        modEnv = flush(modEnv);
        return out;
    }

    // =========================================================================================
    // ANALOG: oscillators and band-limited noise. The kick is new; the rest are the Makinas
    // AnalogDrums models with their controls reordered so slot 0 is pitch and slot 1 is decay.
    // =========================================================================================

    /** One oscillator; a square has polyBLEP corners, so a hat's six squares do not alias. */
    float osc(int i, float hz, bool square = false) {
        using machine_detail::sine;
        const float step = machine_detail::clampTo(hz / static_cast<float>(rate), 0.00001f, 0.42f);
        const float at = phase[i];
        phase[i] += step;
        if (phase[i] >= 1.0f) phase[i] -= 1.0f;
        if (!square) return sine(at);
        auto edge = [&](float t) {
            if (t < step) {
                t /= step;
                return 2.0f * t - t * t - 1.0f;
            }
            if (t > 1.0f - step) {
                t = (t - 1.0f) / step;
                return t * t + 2.0f * t + 1.0f;
            }
            return 0.0f;
        };
        float shifted = at + 0.5f;
        if (shifted >= 1.0f) shifted -= 1.0f;
        return (at < 0.5f ? 1.0f : -1.0f) + edge(at) - edge(shifted);
    }

    /** A crude band: a one-pole high-pass then a one-pole low-pass, in histories h and h+1. */
    float band(float value, float low, float high, int h) {
        hist[h] += low * (value - hist[h]);
        value -= hist[h];
        hist[h + 1] += high * (value - hist[h + 1]);
        return hist[h + 1];
    }

    /** Samples, given as Makinas' models counted them at 44.1 kHz, at this rate. */
    int32_t frames44(float n) const {
        return static_cast<int32_t>(n * static_cast<float>(rate) / 44100.0f);
    }

    void configureAnalog() {
        using namespace machine_detail;
        // Makinas' time curves: 2^(x * n) seconds from a floor, kept as the models had them.
        auto secondsCoef = [&](float seconds) { return decayOver(seconds, rate); };
        env2Coef = 1.0f;
        env3Coef = 1.0f;
        switch (kind) {
            case kMachineAnalogKick: {
                inc = span(p[0], 30.0f, 120.0f) * pitchMul / static_cast<float>(rate);
                envCoef = secondsCoef(span(p[1], 0.05f, 2.0f));
                rampMul = exp2f(p[2] * 4.0f) - 1.0f;
                env3Coef = secondsCoef(span(p[3], 0.003f, 0.15f));
                holdFrames = static_cast<int32_t>(p[4] * 0.08f * static_cast<float>(rate));
                level2 = p[5];
                env2Coef = secondsCoef(0.0007f);
                ratio2 = p[6];
                lowCoef = pole(4000.0f, rate);
                drive = p[7] * 15.0f;
                break;
            }
            case kMachineAnalogSnare: {
                inc = 180.0f * exp2f((p[0] - 0.5f) * 4.0f) * pitchMul;  // hertz here, not cycles
                envCoef = secondsCoef(0.008f * exp2f(p[1] * 8.0f));
                env2Coef = secondsCoef(0.006f * exp2f(p[1] * 7.0f));
                env3Coef = secondsCoef(0.001f * exp2f(p[3] * 6.0f));
                lowCoef = pole(150.0f * exp2f(p[5] * 5.0f), rate);
                highCoef = pole(2000.0f + 12000.0f * p[5], rate);
                break;
            }
            case kMachineAnalogClap: {
                // Slots: tone, decay (the room's), claps, rate, hard, rich, room, room tune.
                burstCount = 2 + static_cast<int>(p[2] * 9.0f);
                burstFrames = static_cast<int32_t>(static_cast<float>(rate) * (0.004f + 0.03f * (1.0f - p[3])));
                if (burstFrames < 1) burstFrames = 1;
                envCoef = secondsCoef(0.002f + 0.008f * (1.0f - p[4]));
                env2Coef = secondsCoef(0.015f * exp2f(p[1] * 7.0f));
                lowCoef = pole((300.0f + 3500.0f * p[0]) * pitchMul, rate);
                highCoef = pole((4000.0f + 12000.0f * p[5]) * pitchMul, rate);
                roomCoef = pole((150.0f + 2500.0f * p[7]) * pitchMul, rate);
                break;
            }
            case kMachineAnalogRim: {
                inc = 800.0f * exp2f(p[0] * 2.5f) * pitchMul;
                envCoef = secondsCoef(0.008f * exp2f(p[1] * 8.0f));
                ratio2 = span(p[3], 1.1f, 2.4f);
                break;
            }
            case kMachineAnalogBell: {
                inc = 280.0f * exp2f(p[0] * 2.0f) * pitchMul;
                envCoef = secondsCoef(0.008f * exp2f(p[1] * 8.0f));
                env3Coef = secondsCoef(0.001f * exp2f(p[3] * 6.0f));
                lowCoef = pole(150.0f + 2000.0f * p[4], rate);
                highCoef = pole(1000.0f + 14000.0f * p[4], rate);
                break;
            }
            case kMachineAnalogClosedHat:
            case kMachineAnalogOpenHat: {
                // Slots: metal, decay, gap, hpf, lpf.
                const float time = (kind == kMachineAnalogClosedHat ? 0.006f : 0.035f) *
                                   exp2f(p[1] * 5.0f) * (1.0f + 2.0f * p[2]);
                envCoef = secondsCoef(time);
                lowCoef = pole(300.0f + 9000.0f * p[3], rate);
                highCoef = pole(800.0f + 16000.0f * p[4], rate);
                inc = (210.0f + 140.0f * p[0]) * pitchMul;
                break;
            }
            case kMachineAnalogCymbal: {
                // Slots: pitch (the inverse of Makinas' size), decay, rich, top, top tune, peak.
                envCoef = secondsCoef(0.035f * exp2f(p[1] * 7.0f));
                lowCoef = pole(400.0f + 3500.0f * p[5], rate);
                highCoef = pole(5000.0f + 12000.0f * p[3], rate);
                inc = (250.0f + 450.0f * p[0]) * pitchMul;
                ratio2 = (2500.0f + 9000.0f * p[4]) * pitchMul;
                break;
            }
            case kMachineAnalogShaker: {
                // Slots: tone, length, attack, reverse, damp, rattle, grain, hard.
                holdFrames = 1 + static_cast<int32_t>(static_cast<float>(rate) * 0.003f * exp2f(p[2] * 7.0f));
                burstFrames = static_cast<int32_t>(static_cast<float>(rate) * 0.002f * exp2f(p[1] * 8.0f));
                envCoef = secondsCoef(0.025f + 0.15f * (1.0f - p[4]));
                env2Coef = secondsCoef(0.0005f + 0.006f * p[6]);
                lowCoef = pole((500.0f + 5000.0f * p[0]) * pitchMul, rate);
                highCoef = pole((2500.0f + 15000.0f * p[0]) * pitchMul, rate);
                break;
            }
            case kMachineAnalogClave:
            default: {
                inc = 700.0f * exp2f(p[0] * 2.5f) * pitchMul;
                envCoef = secondsCoef(0.008f * exp2f(p[1] * 8.0f));
                break;
            }
        }
    }

    void triggerAnalog() {
        env = 1.0f;
        env2 = kind == kMachineAnalogShaker ? 0.0f : 1.0f;
        env3 = 1.0f;
        for (float &ph : phase) ph = 0.0f;
        if (kind == kMachineAnalogClap) burstsLeft = burstCount;
        if (kind == kMachineAnalogKick) env2 = 1.0f;
    }

    float nextAnalog() {
        using namespace machine_detail;
        static constexpr float kMetal[6] = {1.0f, 1.342f, 1.793f, 2.113f, 2.731f, 3.917f};
        const float random = noise(seed);
        float value = 0.0f;
        switch (kind) {
            case kMachineAnalogKick: {
                // A sine whose pitch falls from a ramp, held at full level for [holdFrames], with a
                // click on top and noise under it, then driven: the transistor kick's recipe.
                const float step = inc * (1.0f + rampMul * env3);
                phase[0] += step;
                phase[0] -= floorf(phase[0]);
                float x = sine(phase[0]) * env;
                hist[0] += lowCoef * (random - hist[0]);
                x += hist[0] * ratio2 * env * 0.8f;
                x += env2 * level2 * 0.9f;
                if (drive > 0.0f) x = x * (1.0f + drive) / (1.0f + drive * fabsf(x));
                value = x;
                if (static_cast<int32_t>(age) >= holdFrames) env *= envCoef;
                env2 *= env2Coef;
                env3 *= env3Coef;
                env = flush(env);
                env2 = flush(env2);
                env3 = flush(env3);
                return value * 0.9f;
            }
            case kMachineAnalogSnare: {
                const float f = inc * (1.0f + 3.0f * p[2] * env3);
                const float bodyTone = osc(0, f) + 0.45f * osc(1, f * (1.3f + 1.7f * p[6]));
                const float snap = band(random, lowCoef, highCoef, 0);
                value = bodyTone * env * 0.5f + snap * env2 * p[4];
                const float gain = 1.0f + 15.0f * p[7];
                value = clampTo(value * gain, -1.0f, 1.0f) / (1.0f + 2.0f * p[7]);
                break;
            }
            case kMachineAnalogClap: {
                if (burstsLeft > 0 && static_cast<int32_t>(age) % burstFrames == 0) {
                    env = 1.0f;
                    burstsLeft--;
                }
                const float clap = band(random, lowCoef, highCoef, 0);
                const float room = band(random, roomCoef, 0.5f, 2);
                value = clap * env * (0.5f + 0.5f * p[4]) + room * env2 * p[6] * 0.5f;
                break;
            }
            case kMachineAnalogRim: {
                const float tone = osc(0, inc) + 0.5f * osc(1, inc * ratio2);
                value = clampTo(tone * (1.0f + 10.0f * p[2]), -1.0f, 1.0f) * env;
                break;
            }
            case kMachineAnalogBell: {
                const float f = inc * (1.0f + 0.6f * p[5] * env3);
                const float metal = osc(0, f, true) + osc(1, f * 1.483f, true);
                value = band(metal, lowCoef, highCoef, 0) * env * 0.45f * (0.5f + p[2]);
                value *= 1.0f - p[3] * (1.0f - env3) * 0.8f;
                break;
            }
            case kMachineAnalogClosedHat:
            case kMachineAnalogOpenHat: {
                float tone = 0.0f;
                for (int i = 0; i < 6; i++) tone += osc(i, inc * kMetal[i], true);
                value = band(tone / 6.0f + random * (1.0f - p[0]) * 0.3f, lowCoef, highCoef, 0) * env;
                break;
            }
            case kMachineAnalogCymbal: {
                float tone = 0.0f;
                for (int i = 0; i < 6; i++) {
                    tone += osc(i, inc * kMetal[i] * (1.0f + p[2] * 0.2f * static_cast<float>(i)), true);
                }
                const float top = osc(6, ratio2) * random;
                value = band(tone / 6.0f + top * p[3] * 0.5f, lowCoef, highCoef, 0) * env * (0.6f + p[5]);
                break;
            }
            case kMachineAnalogShaker: {
                const int32_t a = static_cast<int32_t>(age);
                float motion = a < holdFrames ? static_cast<float>(a) / static_cast<float>(holdFrames)
                                              : (a < holdFrames + burstFrames ? 1.0f : env);
                if (a < holdFrames) motion = motion * (1.0f - p[3]) + (1.0f - motion) * p[3];
                if (a < holdFrames + burstFrames) env = 1.0f;
                const float probability = (0.001f + 0.035f * p[5]) * (1.0f - 0.9f * p[4]) * motion *
                                          (44100.0f / static_cast<float>(rate));
                if ((seed & 65535u) < static_cast<uint32_t>(probability * 65536.0f)) env2 = 1.0f;
                const float grains = random * (0.2f + env2 * (0.5f + p[7]));
                value = band(grains, lowCoef, highCoef, 0) * motion;
                break;
            }
            case kMachineAnalogClave:
            default: {
                const float first = osc(0, inc);
                const float second = osc(1, inc * (1.0f + (0.02f + 0.25f * p[4])));
                const int32_t a = static_cast<int32_t>(age);
                const float click = a < frames44(8.0f) ? random * p[5] : 0.0f;
                const int32_t dualAt = frames44(35.0f + 700.0f * p[2]);
                const float dual = (a > dualAt && a < dualAt + frames44(8.0f)) ? p[2] * random : 0.0f;
                value = (first * 0.7f + second * p[3] * 0.4f) * env + click + dual;
                break;
            }
        }
        env *= envCoef;
        env2 *= env2Coef;
        env3 *= env3Coef;
        for (float &h : hist) h = flush(h);
        env = flush(env);
        env2 = flush(env2);
        env3 = flush(env3);
        return value * 0.65f;
    }

    // =========================================================================================
    // MODAL: a strike, filtered by how hard the hammer is, into a bank of two-pole resonators
    // tuned to a membrane's, a bar's or a plate's mode ratios. The Makinas PhysicalDrums models,
    // with Makinas' controls in [q] in the order they were written, so the port reads like the
    // original; only the shaker's are reordered on the way in.
    // =========================================================================================

    bool modalCymbal() const {
        return kind == kMachineModalRide || kind == kMachineModalCrash || kind == kMachineModalHat;
    }

    void configureModal() {
        using namespace machine_detail;
        for (int i = 0; i < kMachineParams; i++) q[i] = p[i];
        if (kind == kMachineModalShaker) {
            // Slots: pitch (the inverse of Makinas' size), decay, grains, grain length, hard.
            q[0] = p[2];
            q[1] = p[1];
            q[2] = p[3];
            q[3] = 0.0f;
            q[4] = 1.0f - p[0];
            q[5] = p[4];
            q[6] = 0.0f;
            q[7] = 0.0f;
        }
        rateScale = 44100.0f / static_cast<float>(rate);
        const bool cymbal = modalCymbal();
        // A hat's plate is smaller than a ride's, so its modes start higher and reach the top octave.
        float base = kind == kMachineModalHat ? 420.0f : 160.0f;
        switch (kind) {
            case kMachineModalKick: base = 35.0f; break;
            case kMachineModalSnare: base = 100.0f; break;
            case kMachineModalTom: base = 65.0f; break;
            case kMachineModalBar: base = 180.0f; break;
            case kMachineModalRim: base = 450.0f; break;
            default: break;
        }
        modalPitch = base * exp2f(q[0] * (cymbal ? 2.0f : 3.0f));
        decaySeconds = 0.008f * exp2f(q[1] * 8.0f);
        if (cymbal) decaySeconds *= 3.0f;
        if (kind == kMachineModalTom) modalPitch /= 0.6f + 1.8f * q[6];
        if (kind == kMachineModalShaker) {
            modalPitch = 500.0f + 5000.0f * (1.0f - q[4]);
            decaySeconds = 0.03f * exp2f(q[1] * 5.0f);
        }
        modalPitch *= pitchMul;
        const bool hammer = kind == kMachineModalKick || kind == kMachineModalTom;
        const float softness = hammer ? q[3] : 1.0f - q[2];
        excitationLength = static_cast<uint32_t>((6.0f + softness * softness * 300.0f) / rateScale);
        if (excitationLength < 1) excitationLength = 1;
        excitationPole = pole(700.0f + 15000.0f * (1.0f - softness), rate);
        const float wireDecay = kind == kMachineModalSnare ? q[6] : (kind == kMachineModalRim ? q[5] : q[1]);
        wirePole = decayOver(0.003f * exp2f(wireDecay * 8.0f), rate);
        wireLowCoef = 1.0f - powf(1.0f - 0.12f, rateScale);
        bodyPole = decayOver(decaySeconds, rate);
        tensionPole = decayOver(0.009f + 0.035f * q[1], rate);
        collisionPole = decayOver(0.0005f + 0.009f * (kind == kMachineModalShaker ? q[2] : q[3]), rate);
        chokeCoef = powf(0.992f, rateScale);
        chokeFrame = (cymbal && q[7] < 0.992f)
                         ? static_cast<uint32_t>(static_cast<float>(rate) * 0.005f * exp2f(q[7] * 9.0f))
                         : 0xffffffffu;
        configureModes(tension);
    }

    void configureModes(float tensionNow) {
        using namespace machine_detail;
        static constexpr float kDrum[12] = {1.0f, 1.59f, 2.14f, 2.30f, 2.65f, 2.92f,
                                            3.16f, 3.50f, 3.60f, 4.06f, 4.15f, 4.61f};
        static constexpr float kPlate[12] = {1.0f, 1.31f, 1.79f, 2.17f, 2.73f, 3.43f,
                                             4.11f, 5.09f, 6.31f, 7.79f, 9.13f, 11.73f};
        const bool cymbal = modalCymbal();
        modeCount = kind == kMachineModalShaker ? 4
                    : (cymbal || kind == kMachineModalTom) ? 12
                    : kind == kMachineModalBar ? 8
                                                : 6;
        const float tensionAmount = (kind == kMachineModalKick || kind == kMachineModalSnare) ? q[4]
                                    : kind == kMachineModalBar ? q[3]
                                                               : 0.0f;
        const float hitPitch = 1.0f + 0.25f * tensionAmount * tensionNow;
        const bool plate = kind == kMachineModalBar || kind == kMachineModalShaker || cymbal;
        const float nyquist = 0.45f * static_cast<float>(rate);
        for (int i = 0; i < modeCount; i++) {
            Mode &m = modes[i];
            const float spread = static_cast<float>(i) / static_cast<float>(modeCount - 1);
            float r = plate ? kPlate[i] : kDrum[i];
            if (kind == kMachineModalTom && (i & 1)) r *= 0.7f + 0.6f * q[4];
            if (kind == kMachineModalRim) r = kPlate[i] * (1.0f + 0.35f * q[3] * spread);
            const float hz = clampTo(modalPitch * r * hitPitch, 20.0f, nyquist < 16000.0f ? nyquist : 16000.0f);
            const float damping = (kind == kMachineModalKick || kind == kMachineModalTom || cymbal) ? q[5] : 0.25f;
            float seconds = decaySeconds / (1.0f + spread * (2.0f + 14.0f * damping));
            if (cymbal) seconds *= 0.5f + 2.0f * q[3];
            if (kind == kMachineModalShaker) seconds = 0.001f + 0.035f * q[2];
            const float radius = decayOver(seconds, rate);
            const float w = hz / static_cast<float>(rate);
            m.cross = 2.0f * radius * sine(w + 0.25f);
            m.radius2 = radius * radius;
            float weight = (0.25f + 0.75f * q[2] * spread) / (1.0f + 0.4f * static_cast<float>(i));
            if (i == 0) weight = 1.0f;
            if (kind == kMachineModalTom) {
                weight *= 0.15f + fabsf(sine((static_cast<float>(i) + 1.0f) * (0.05f + 0.4f * q[7])));
            }
            if (cymbal) {
                weight *= i < 3 ? 0.3f + 1.7f * q[6] : 0.2f + 1.8f * q[4];
                weight *= 0.3f + q[3];
            }
            if (kind == kMachineModalShaker) weight = 0.5f + q[5] * spread;
            // Scaled by sin(w), so a mode rings at [weight] after an impulse whatever its pitch.
            m.gain = weight * sine(w) * (0.5f + 0.5f * q[2]);
        }
    }

    void triggerModal() {
        excitation = wire = body = tension = 1.0f;
        collision = 0.0f;
        configureModes(1.0f);
    }

    float nextModal() {
        using namespace machine_detail;
        const bool tensioned = kind == kMachineModalKick || kind == kMachineModalSnare || kind == kMachineModalBar;
        if (tensioned && (age & 31u) == 0) configureModes(tension);
        const float random = noise(seed);
        float strike = 0.0f;
        const bool hammer = kind == kMachineModalKick || kind == kMachineModalTom;
        if (age < excitationLength) {
            const float position = static_cast<float>(age) / static_cast<float>(excitationLength);
            const float shape = sine(position * 0.5f);
            // Divided by the strike's length, so its total push is the same at any sample rate.
            strike = shape * (hammer ? 1.0f : random) * (0.2f + 0.8f * q[2]) /
                     static_cast<float>(excitationLength) * 8.0f;
        }
        if (kind == kMachineModalShaker) {
            const float chance = (0.0002f + 0.025f * q[0]) * body * rateScale;
            if ((seed & 65535u) < static_cast<uint32_t>(chance * 65536.0f)) collision = 1.0f;
            strike = random * collision * (0.2f + 0.8f * q[5]);
        } else if (kind == kMachineModalHat) {
            const float chance = 0.006f * q[2] * body * rateScale;
            if ((seed & 65535u) < static_cast<uint32_t>(chance * 65536.0f)) collision = 1.0f;
            strike += random * collision * 0.15f;
        }
        excitationLow += excitationPole * (strike - excitationLow);
        float value = 0.0f;
        for (int i = 0; i < modeCount; i++) {
            Mode &m = modes[i];
            float y = m.cross * m.y1 - m.radius2 * m.y2 + excitationLow * m.gain;
            // Bounded, as Makinas bounds it: a live frequency jump or repeated hard strikes would
            // otherwise ring a mode up without limit.
            y = clampTo(y, -4.0f, 4.0f);
            m.y2 = m.y1;
            m.y1 = flush(y);
            value += y;
        }
        if (kind == kMachineModalSnare || kind == kMachineModalRim) {
            wireLow += wireLowCoef * (random - wireLow);
            const float volume = kind == kMachineModalSnare ? q[5] : q[4];
            value += (random - wireLow) * wire * volume * 0.45f;
            value *= 0.5f + q[3] * 0.5f;
        }
        if (age >= chokeFrame) {
            body *= chokeCoef;
            for (int i = 0; i < modeCount; i++) {
                modes[i].y1 *= chokeCoef;
                modes[i].y2 *= chokeCoef;
            }
        }
        body *= bodyPole;
        wire *= wirePole;
        tension *= tensionPole;
        collision *= collisionPole;
        excitationLow = flush(excitationLow);
        wireLow = flush(wireLow);
        body = flush(body);
        wire = flush(wire);
        tension = flush(tension);
        collision = flush(collision);
        return value * 0.4f;
    }
};

/**
 * A part's machine variation: where each control has wandered to, hit by hit (M6).
 *
 * D8 for a drum. A Walk's breakpoints drift a little every cycle and gravity leans them home, so a
 * part never repeats and never stops being itself; this does the same to a machine's eight
 * controls, once per strike. Value drift is how far the timbre controls step, duration drift how far
 * the pitch does, gravity how hard both lean back, and the drift law how a step is drawn: Walk A's
 * four controls, read for what they mean on a drum (docs/drum-machines.md M6). At zero drift the
 * hit is exactly what is dialled, every time; that is asserted.
 */
struct MachineVary {
    float offset[kMachineParams] = {};
    KotlinRandom rng;
    int64_t hailstone = 0;
    int64_t seededWith = 0;
    bool seeded = false;

    /** Draw from [seed]'s own stream, apart from the Walk's: varying a drum must not move its Walk. */
    void seed(int64_t s) {
        if (seeded && s == seededWith) return;
        seeded = true;
        seededWith = s;
        rng.seedWith(s ^ 0x6d616368696e65LL);
        hailstone = 0;
    }

    /** One draw in roughly [-1, 1] by the law, as the Walk draws (see `Walk::sample`). */
    float draw(DriftDistribution law) {
        float raw;
        switch (law) {
            case DriftDistribution::UNIFORM:
                raw = rng.nextFloat() * 2.0f - 1.0f;
                break;
            case DriftDistribution::GAUSSIAN: {
                double u1 = rng.nextDouble();
                if (!(u1 >= 1e-12)) u1 = 1e-12;
                const double u2 = rng.nextDouble();
                raw = static_cast<float>(std::sqrt(-2.0 * std::log(u1)) *
                                         std::cos(2.0 * walk_limits::PI * u2) / 3.0);
                break;
            }
            case DriftDistribution::CAUCHY: {
                double u = rng.nextDouble();
                if (!(u >= 1e-6)) u = 1e-6;
                if (u > 1.0 - 1e-6) u = 1.0 - 1e-6;
                raw = static_cast<float>(std::tan(walk_limits::PI * (u - 0.5)) / 8.0);
                break;
            }
            case DriftDistribution::ARCSINE: {
                const double u = rng.nextDouble();
                raw = static_cast<float>(2.0 * std::asin(2.0 * u - 1.0) / walk_limits::PI);
                break;
            }
            case DriftDistribution::HAILSTONE:
            default:
                if (hailstone <= 1 || hailstone > walk_limits::HAILSTONE_CEILING) {
                    hailstone = rng.nextLong(2, static_cast<int64_t>(1) << 20);
                }
                if (hailstone % 2 == 0) {
                    hailstone /= 2;
                    raw = -walk_limits::HAILSTONE_DESCENT;
                } else {
                    hailstone = 3 * hailstone + 1;
                    raw = 1.0f;
                }
                break;
        }
        return std::isfinite(raw) ? raw : 0.0f;
    }

    /** One hit's step: wander, then lean home, as a breakpoint does at its crossing. */
    void step(float valueDrift, float durationDrift, float gravity, DriftDistribution law) {
        const float g = clampUnit(gravity);
        for (int i = 0; i < kMachineParams; i++) {
            const float amount = i == 0 ? clampUnit(durationDrift) * kMachinePitchVaryScale
                                        : clampUnit(valueDrift) * kMachineVaryScale;
            if (!(amount > 0.0f)) continue;
            const float wandered = walkFold(offset[i] + draw(law) * amount, -kMachineVaryLimit, kMachineVaryLimit);
            offset[i] = wandered - wandered * g;
        }
    }

    /**
     * What one hit plays: each control where it is set, carried by its offset only while the
     * matching drift is up, and by as much of it as the control's [depth] lets through. Turning
     * drift to zero gives back the dialled sound at once, and turning it up again resumes from where
     * the part had wandered to.
     *
     * The depth scales what is *heard*, never what is drawn: every control steps on every strike
     * whatever its depth, so holding one still leaves the others' streams exactly as they were, and
     * turning it back up finds it where it would have wandered to. At a depth of 1 the hit is the one
     * the variation always played (asserted bit for bit).
     */
    void apply(const float *set, float valueDrift, float durationDrift, const float *depth, float *out) const {
        for (int i = 0; i < kMachineParams; i++) {
            const bool live = i == 0 ? durationDrift > 0.0f : valueDrift > 0.0f;
            out[i] = clampUnit(set[i] + (live ? offset[i] * depth[i] : 0.0f));
        }
    }
};

/**
 * Renders one hit of [kind] at [params] into [out], from silence: what the panel draws as the
 * machine's picture. Its own voice on the caller's stack, so it is safe on any thread and never
 * touches the pool the callback owns. Returns how many frames sounded before the hit finished.
 */
inline int32_t renderMachineHit(uint8_t kind, const float *params, int32_t sampleRate, float *out,
                                int32_t frames) {
    MachineVoice v;
    v.select(kind, sampleRate);
    v.configure(params, 1.0f);
    v.trigger();
    int32_t sounded = 0;
    for (int32_t i = 0; i < frames; i++) {
        out[i] = v.next();
        if (!v.done()) sounded = i + 1;
    }
    return sounded;
}

} // namespace kollatz

#endif // KOLLATZ_MACHINES_H
