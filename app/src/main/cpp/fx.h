// The two effects on the send buses: the space, a reverb, and the echo, a delay.
//
// Split out of parts.h for the reason parts.h was split out of audio_engine.cpp: nothing here
// includes AAudio or JNI, so src/test/cpp compiles it for the host and asserts on it. Both effects
// are global, belong to the audio callback, and take their settings through [FxParam]-indexed
// atomics that the callback adopts when they move (see audio_engine.cpp). docs/effects.md has the
// design; what follows is what holds it together.
//
// Three rules hold for both, and the tests hold them to it:
//
//  - **No allocation, no .data.** Static storage sized for 96 kHz, and every member zero until
//    [init] supplies the defaults, so a global instance is constant-initialised to zeros and the
//    linker puts it in .bss: it ships as nothing. (The space once put 256 KB of zeros in the APK
//    by having four non-zero member defaults; see the history of parts.h.)
//  - **Silence is free.** When nothing is sent and the tail has died, an effect returns before it
//    touches a sample.
//  - **Nothing a hand or a lock does can click.** Gains and routings ramp across a chunk, times
//    glide as tape does, and a switch (freeze, mode, diffusion) crossfades.
//
// And one more for the space alone: **its defaults are the space that shipped.** Every setting
// added here starts where it changes nothing, and with those defaults the arithmetic is the old
// arithmetic, sample for sample — `checkSpaceIsTheOldSpace` keeps a copy of the old class and
// compares. A project saved before these settings existed sounds as it did.

#ifndef KOLLATZ_FX_H
#define KOLLATZ_FX_H

#include <cmath>
#include <cstdint>
#include <cstring>

#include "walk.h"

namespace kollatz {

/**
 * Which effect setting a value from the UI is for. **Mirrors `data/FxSettings.kt` (`FxParam`)**;
 * the mirror test holds the two together. Crosses JNI and is never saved, so the order is free —
 * but both sides have to agree on it.
 */
enum FxParam : uint8_t {
    kFxSpaceDecay = 0,
    kFxSpaceDamping = 1,
    kFxSpaceReturn = 2,
    kFxSpaceSize = 3,
    kFxSpacePredelay = 4,
    kFxSpaceDiffusion = 5,
    kFxSpaceLowCut = 6,
    kFxSpaceWidth = 7,
    kFxSpaceMotion = 8,
    kFxSpaceShimmer = 9,
    kFxSpaceInterval = 10,
    kFxSpaceFreeze = 11,
    kFxSpaceDuck = 12,
    kFxEchoTime = 13,
    kFxEchoFeedback = 14,
    kFxEchoMode = 15,
    kFxEchoHighCut = 16,
    kFxEchoLowCut = 17,
    kFxEchoDrive = 18,
    kFxEchoSpread = 19,
    kFxEchoWow = 20,
    kFxEchoSmear = 21,
    kFxEchoFreeze = 22,
    kFxEchoDuck = 23,
    kFxEchoReturn = 24,
    kFxEchoToSpace = 25,
    kFxCount = 26,
};

// ---- the space's bounds: mirrored by SpaceSettings in data/InternalPart.kt ----------------------

constexpr float kDefaultDecaySeconds = 2.5f;
constexpr float kDefaultDamping = 0.35f;
constexpr float kDefaultReturnDb = -6.0f;
constexpr float kMinDecaySeconds = 0.2f;
constexpr float kMaxDecaySeconds = 20.0f;
constexpr float kMinReturnDb = -40.0f;
constexpr float kMaxReturnDb = 6.0f;
/** How far the lines stretch: a quarter is a box, two is a hall twice the size of the default. */
constexpr float kMinSpaceSize = 0.25f;
constexpr float kMaxSpaceSize = 2.0f;
constexpr float kMaxPredelayMs = 300.0f;
/** A low cut at its minimum is off: the input reaches the network untouched. */
constexpr float kMinLowCutHz = 20.0f;
constexpr float kMaxSpaceLowCutHz = 1000.0f;
/** What the shimmer shifts by, in semitones, by its interval's index. */
constexpr int kShimmerIntervalCount = 5;
constexpr int kShimmerIntervals[kShimmerIntervalCount] = {12, 7, 5, -12, 24};

// ---- the echo's bounds: mirrored by EchoSettings ------------------------------------------------

constexpr float kMinEchoSeconds = 0.02f;
constexpr float kMaxEchoSeconds = 2.0f;
constexpr float kDefaultEchoSeconds = 0.375f;
/** Past one, on purpose: the loop saturates rather than explodes, which is the runaway people play. */
constexpr float kMaxEchoFeedback = 1.1f;
constexpr float kDefaultEchoFeedback = 0.45f;
constexpr int kEchoModes = 3;  // mono, stereo, ping-pong
constexpr float kMinEchoHighCutHz = 500.0f;
constexpr float kMaxEchoHighCutHz = 20000.0f;
constexpr float kDefaultEchoHighCutHz = 6000.0f;
constexpr float kMaxEchoLowCutHz = 2000.0f;
constexpr float kDefaultEchoLowCutHz = 80.0f;
/** The right side's extra time at full spread. */
constexpr float kMaxSpreadSeconds = 0.03f;

namespace fx_detail {

constexpr float kTwoPi = 6.28318530718f;

/** A value that walks to its target across one chunk in a straight line, landing exactly. */
struct Ramp {
    float value;
    float step;
    float target;

    void begin(float to, int32_t frames) {
        target = to;
        step = frames > 0 && to != value ? (to - value) / static_cast<float>(frames) : 0.0f;
    }
    float next() {
        const float v = value;
        value += step;
        return v;
    }
    /** At the end of the chunk: exactly the target, so error in the steps never accumulates. */
    void end() {
        value = target;
        step = 0.0f;
    }
    void snap(float to) {
        value = target = to;
        step = 0.0f;
    }
    bool still() const { return step == 0.0f; }
};

/** [now] moved towards [target] as a one-pole of time constant [tau] seconds would in [frames]. */
inline float glide(float now, float target, int32_t frames, float tau, int32_t rate, float close) {
    const float k = expf(-static_cast<float>(frames) / (tau * static_cast<float>(rate)));
    const float next = target + (now - target) * k;
    return fabsf(next - target) < close ? target : next;
}

/** [now] moved towards [target] by at most [by]. */
inline float approach(float now, float target, float by) {
    if (now < target) return now + by < target ? now + by : target;
    return now - by > target ? now - by : target;
}

/** The coefficient of `y += (x - y) * a` for a one-pole low-pass at [hz]. */
inline float lowPassCoefficient(float hz, int32_t rate) {
    return 1.0f - expf(-kTwoPi * hz / static_cast<float>(rate));
}

/** A sine and cosine turned by multiplication, not by calling sinf per sample. */
struct Rotor {
    float c;
    float s;
    float cw;
    float sw;

    void start(float hz, int32_t rate, float phase) {
        const float w = kTwoPi * hz / static_cast<float>(rate);
        cw = cosf(w);
        sw = sinf(w);
        c = cosf(phase);
        s = sinf(phase);
    }
    void tick() {
        const float c2 = c * cw - s * sw;
        s = s * cw + c * sw;
        c = c2;
    }
    /** Once a chunk: the product drifts off the unit circle by rounding, and this puts it back. */
    void renormalise() {
        const float m = c * c + s * s;
        if (m > 0.0f) {
            const float inv = 1.0f / sqrtf(m);
            c *= inv;
            s *= inv;
        }
    }
};

/** Schroeder's allpass: flat in level, smeared in time. */
inline float allpass(float *buf, int len, int &pos, float x, float g) {
    const float d = buf[pos];
    const float v = x + g * d;
    const float y = d - g * v;
    buf[pos] = v;
    if (++pos >= len) pos = 0;
    return y;
}

/** The ring's sample [delay] behind [w], read between samples by a straight line. */
inline float readLinear(const float *buf, int mask, int w, float delay) {
    const int di = static_cast<int>(delay);
    const float f = delay - static_cast<float>(di);
    const float a = buf[(w - di) & mask];
    // Exactly [a] when the delay is whole: 0 times a finite difference is 0, and a + 0 is a.
    return a + f * (buf[(w - di - 1) & mask] - a);
}

/**
 * The same through four points (Catmull-Rom). What a modulated echo needs: a straight line between
 * samples dulls every repeat a little more, and this does not. Its gain never passes one at any
 * frequency or fraction, which is what lets a frozen loop hold without growing.
 */
inline float readHermite(const float *buf, int mask, int w, float delay) {
    const int di = static_cast<int>(delay);
    const float f = delay - static_cast<float>(di);
    const float xm1 = buf[(w - di + 1) & mask];
    const float x0 = buf[(w - di) & mask];
    const float x1 = buf[(w - di - 1) & mask];
    const float x2 = buf[(w - di - 2) & mask];
    const float c1 = 0.5f * (x1 - xm1);
    const float c2 = xm1 - 2.5f * x0 + 2.0f * x1 - 0.5f * x2;
    const float c3 = 0.5f * (x2 - xm1) + 1.5f * (x0 - x1);
    return ((c3 * f + c2) * f + c1) * f + x0;
}

inline float finiteOr(float v, float fallback) { return std::isfinite(v) ? v : fallback; }

inline float clampTo(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

inline float dbToGain(float db) { return powf(10.0f, db / 20.0f); }

} // namespace fx_detail

/**
 * The space: a reverb on the send bus, returned into both speakers.
 *
 * At heart the network that shipped first, and still written here rather than taken from Faust's
 * JPverb or Greyhole (both MIT, see docs/synth-voice.md) because what it needs is small: eight
 * delay lines with a Householder matrix — the textbook construction (Jot, Stautner and Puckette) —
 * a one-pole low-pass in each loop for damping, and a decay set as T60. The lengths are mutually
 * prime so the lines do not reinforce one frequency, and the taps alternate lines between the
 * speakers, which is what makes a mono send come back wide.
 *
 * Around it, each in the place it costs least:
 *  - **Before the network**, on one mono signal: the duck's follower, a low cut, the pre-delay and
 *    four allpass diffusers, which turn a click into a wash before the lines see it.
 *  - **In the lines**: size, which stretches all eight together and glides there, so a sweep is
 *    heard as the room bending rather than as a click; motion, which wobbles each line's read by
 *    its own slow sine and breaks up the ringing a static network has; freeze, which takes the
 *    loss out of the loop and the input off it; and shimmer, a pitch shifter in four of the eight
 *    loops, crossfaded so the loop can never gain.
 *  - **After**, on the two taps: width, and the duck itself.
 *
 * Static storage sized for 96 kHz (about 900 KB, all of it .bss): the callback may not allocate.
 */
class Space {
public:
    static constexpr int kLines = 8;
    static constexpr int kLineSize = 16384;
    static constexpr int kLineMask = kLineSize - 1;
    static constexpr int kPreSize = 32768;
    static constexpr int kPreMask = kPreSize - 1;
    static constexpr int kDiffusers = 4;
    static constexpr int kDiffuserSize = 1024;
    static constexpr int kShifters = 4;
    static constexpr int kShiftSize = 8192;
    static constexpr int kShiftMask = kShiftSize - 1;

    void prepare(int32_t sampleRate) {
        init();
        sampleRate_ = sampleRate > 0 ? sampleRate : 48000;
        const int32_t rate = sampleRate_;
        static const int base[kLines] = {1117, 1291, 1453, 1621, 1789, 1951, 2113, 2297};
        // Dattorro's input diffusers, scaled to 48 kHz and shortened, so diffusion smears a hit
        // without becoming a pre-delay of its own.
        static const int diffuser[kDiffusers] = {137, 103, 367, 269};
        static const float motionHz[kLines] = {0.31f, 0.43f, 0.57f, 0.67f, 0.79f, 0.89f, 1.03f, 1.13f};
        for (int i = 0; i < kLines; i++) {
            const int n = static_cast<int>(static_cast<int64_t>(base[i]) * rate / 48000);
            baseLen_[i] = static_cast<float>(n < 1 ? 1 : n);
            lenNow_[i] = baseLen_[i] * size_;
            lp_[i] = 0.0f;
            std::memset(buf_[i], 0, sizeof buf_[i]);
            motion_[i].start(motionHz[i], rate, fx_detail::kTwoPi * static_cast<float>(i) / kLines);
        }
        for (int i = 0; i < kDiffusers; i++) {
            const int n = static_cast<int>(static_cast<int64_t>(diffuser[i]) * rate / 48000);
            diffLen_[i] = n < 1 ? 1 : (n >= kDiffuserSize ? kDiffuserSize - 1 : n);
            diffPos_[i] = 0;
            std::memset(diff_[i], 0, sizeof diff_[i]);
        }
        for (int i = 0; i < kShifters; i++) std::memset(shift_[i], 0, sizeof shift_[i]);
        std::memset(pre_, 0, sizeof pre_);
        w_ = 0;
        preW_ = 0;
        shiftW_ = 0;
        shiftPhase_ = 0.0f;
        lowCut_ = 0.0f;
        env_ = 0.0f;
        // Empty, so already idle: a space nothing has been sent to does no work from the first call.
        idle_ = static_cast<int64_t>(1) << 40;
        quiet_ = true;
        sizeNow_ = size_;
        for (int i = 0; i < kLines; i++) lenNow_[i] = baseLen_[i] * sizeNow_;
        preNow_ = predelayMs_ * 0.001f * static_cast<float>(rate);
        freezeNow_ = freeze_ ? 1.0f : 0.0f;
        diffusing_ = false;
        diffMix_.snap(0.0f);
        motionDepth_.snap(motionTarget());
        shimmerMix_.snap(shimmer_);
        width_.snap(widthTarget_);
        out_.snap(return_ * 0.35f);
        prepared_ = true;
    }

    void setDecay(float seconds) {
        init();
        decay_ = fx_detail::clampTo(fx_detail::finiteOr(seconds, kDefaultDecaySeconds), kMinDecaySeconds, kMaxDecaySeconds);
    }

    void setDamping(float damping) {
        init();
        damping_ = clampUnit(damping) * 0.9f;
    }

    void setReturnDb(float db) {
        init();
        return_ = fx_detail::dbToGain(fx_detail::clampTo(fx_detail::finiteOr(db, kDefaultReturnDb), kMinReturnDb, kMaxReturnDb));
    }

    void setSize(float factor) {
        init();
        size_ = fx_detail::clampTo(fx_detail::finiteOr(factor, 1.0f), kMinSpaceSize, kMaxSpaceSize);
    }

    void setPredelayMs(float ms) {
        init();
        predelayMs_ = fx_detail::clampTo(fx_detail::finiteOr(ms, 0.0f), 0.0f, kMaxPredelayMs);
    }

    void setDiffusion(float amount) {
        init();
        diffusion_ = clampUnit(amount);
    }

    void setLowCutHz(float hz) {
        init();
        lowCutHz_ = fx_detail::clampTo(fx_detail::finiteOr(hz, kMinLowCutHz), kMinLowCutHz, kMaxSpaceLowCutHz);
    }

    void setWidth(float width) {
        init();
        widthTarget_ = std::isfinite(width) ? clampUnit(width) : 1.0f;
    }

    void setMotion(float amount) {
        init();
        motion_amount_ = clampUnit(amount);
    }

    void setShimmer(float amount) {
        init();
        shimmer_ = clampUnit(amount);
    }

    /** One of [kShimmerIntervals], by index; anything else is the first. */
    void setInterval(int index) {
        init();
        interval_ = index >= 0 && index < kShimmerIntervalCount ? index : 0;
    }

    void setFreeze(bool on) {
        init();
        freeze_ = on;
    }

    void setDuck(float amount) {
        init();
        duck_ = clampUnit(amount);
    }

    float decay() const { return ready_ ? decay_ : kDefaultDecaySeconds; }

    /** Whether the last call returned without working: nothing sent, and nothing left to hear. */
    bool idle() const { return idleNow_; }

    /** Adds the space's answer to [send] into [left] and [right]. */
    void process(const float *send, float *left, float *right, int32_t frames) {
        if (!prepared_) prepare(48000);
        if (frames <= 0) return;
        bool silentIn = true;
        for (int32_t i = 0; i < frames; i++) {
            if (send[i] != 0.0f) {
                silentIn = false;
                break;
            }
        }
        // Idle once nothing has been sent for twice the tail and the output has gone quiet: the
        // second half is what keeps a long shimmer, which outlives its T60, from being cut off.
        // Frozen, the tail never ends by itself, so only the quiet counts — after long enough for
        // anything still circulating to have come round a line.
        const int64_t lineSpan = static_cast<int64_t>(baseLen_[kLines - 1] * kMaxSpaceSize) * 2;
        const int64_t tail = freeze_ ? lineSpan : static_cast<int64_t>(decay_ * static_cast<float>(rate())) * 2;
        if (silentIn) {
            idle_ += frames;
            if (idle_ > tail && idle_ > lineSpan / 2 && quiet_) {
                settle();
                idleNow_ = true;
                return;
            }
        } else {
            idle_ = 0;
        }
        idleNow_ = false;
        run(send, left, right, frames);
    }

private:
    float buf_[kLines][kLineSize] = {};
    float pre_[kPreSize] = {};
    float diff_[kDiffusers][kDiffuserSize] = {};
    float shift_[kShifters][kShiftSize] = {};
    float baseLen_[kLines] = {};
    float lenNow_[kLines] = {};
    float lp_[kLines] = {};
    float gain_[kLines] = {};
    fx_detail::Rotor motion_[kLines] = {};
    int diffLen_[kDiffusers] = {};
    int diffPos_[kDiffusers] = {};
    int w_ = 0;
    int preW_ = 0;
    int shiftW_ = 0;
    float shiftPhase_ = 0.0f;
    float lowCut_ = 0.0f;
    float env_ = 0.0f;
    float sizeNow_ = 0.0f;
    float preNow_ = 0.0f;
    float freezeNow_ = 0.0f;
    fx_detail::Ramp diffMix_ = {};
    fx_detail::Ramp motionDepth_ = {};
    fx_detail::Ramp shimmerMix_ = {};
    fx_detail::Ramp width_ = {};
    fx_detail::Ramp out_ = {};
    bool diffusing_ = false;

    // Settings. Zero until [init], which gives them their defaults the first time anything touches
    // the space: see the file's comment for why they are not member initialisers.
    float decay_ = 0.0f;
    float damping_ = 0.0f;
    float return_ = 0.0f;
    float size_ = 0.0f;
    float predelayMs_ = 0.0f;
    float diffusion_ = 0.0f;
    float lowCutHz_ = 0.0f;
    float widthTarget_ = 0.0f;
    float motion_amount_ = 0.0f;
    float shimmer_ = 0.0f;
    int interval_ = 0;
    bool freeze_ = false;
    float duck_ = 0.0f;

    int32_t sampleRate_ = 0;
    int64_t idle_ = 0;
    bool quiet_ = false;
    bool idleNow_ = false;
    bool prepared_ = false;
    bool ready_ = false;

    /** Which shifter a line's loop runs through, or -1: two on each side. */
    static int shifterOf(int line) {
        static const int slot[kLines] = {0, -1, -1, 1, 2, -1, -1, 3};
        return slot[line];
    }

    int32_t rate() const { return sampleRate_ > 0 ? sampleRate_ : 48000; }

    void init() {
        if (ready_) return;
        ready_ = true;
        decay_ = kDefaultDecaySeconds;
        damping_ = kDefaultDamping * 0.9f;
        return_ = fx_detail::dbToGain(kDefaultReturnDb);
        size_ = 1.0f;
        predelayMs_ = 0.0f;
        diffusion_ = 0.0f;
        lowCutHz_ = kMinLowCutHz;
        widthTarget_ = 1.0f;
        motion_amount_ = 0.0f;
        shimmer_ = 0.0f;
        interval_ = 0;
        freeze_ = false;
        duck_ = 0.0f;
    }

    /** At most about 0.6 ms either way at full motion: a chorus on the tail, not a vibrato. */
    float motionTarget() const { return motion_amount_ * 0.0006f * static_cast<float>(rate()); }

    /** While idle: whatever was gliding has arrived, since there was nothing to hear it on the way. */
    void settle() {
        sizeNow_ = size_;
        for (int k = 0; k < kLines; k++) lenNow_[k] = baseLen_[k] * sizeNow_;
        preNow_ = predelayMs_ * 0.001f * static_cast<float>(rate());
        freezeNow_ = freeze_ ? 1.0f : 0.0f;
        motionDepth_.snap(motionTarget());
        shimmerMix_.snap(shimmer_);
        width_.snap(widthTarget_);
        out_.snap(return_ * 0.35f);
        diffMix_.snap(diffusion_ > 0.0f ? 1.0f : 0.0f);
        if (diffusion_ <= 0.0f) diffusing_ = false;
    }

    void run(const float *send, float *left, float *right, int32_t frames) {
        using namespace fx_detail;
        const int32_t r = rate();
        const float n = static_cast<float>(frames);

        // Per chunk: where each glide lands by the end of it, walked in a straight line within.
        sizeNow_ = glide(sizeNow_, size_, frames, 0.3f, r, 1e-5f);
        float lenStep[kLines];
        for (int k = 0; k < kLines; k++) {
            const float end = baseLen_[k] * sizeNow_;
            lenStep[k] = end != lenNow_[k] ? (end - lenNow_[k]) / n : 0.0f;
        }
        const float preTarget = predelayMs_ * 0.001f * static_cast<float>(r);
        const float preStart = preNow_;
        const float preEnd = glide(preNow_, preTarget, frames, 0.08f, r, 0.01f);
        const float preStep = preEnd != preStart ? (preEnd - preStart) / n : 0.0f;
        const bool preActive = preStart > 0.0f || preEnd > 0.0f;

        const float freezeStart = freezeNow_;
        freezeNow_ = approach(freezeNow_, freeze_ ? 1.0f : 0.0f, n / (0.05f * static_cast<float>(r)));
        Ramp inGain = {1.0f - freezeStart, 0.0f, 0.0f};
        inGain.begin(1.0f - freezeNow_, frames);

        // The loss per pass for each line's length at the chunk's end, as T60; freezing takes it out.
        for (int k = 0; k < kLines; k++) {
            const float len = baseLen_[k] * sizeNow_;
            const float g = powf(10.0f, -3.0f * len / (decay_ * static_cast<float>(r)));
            gain_[k] = freezeNow_ > 0.0f ? g + (1.0f - g) * freezeNow_ : g;
        }
        const float damping = freezeNow_ > 0.0f ? damping_ * (1.0f - freezeNow_) : damping_;

        const bool lowCutting = lowCutHz_ > kMinLowCutHz;
        const float lowCutA = lowCutting ? lowPassCoefficient(lowCutHz_, r) : 0.0f;

        if (diffusion_ > 0.0f && !diffusing_) {
            // Engaging from rest: the diffusers start empty rather than replaying their last use.
            for (int i = 0; i < kDiffusers; i++) std::memset(diff_[i], 0, sizeof diff_[i]);
            diffusing_ = true;
        }
        diffMix_.begin(approach(diffMix_.value, diffusion_ > 0.0f ? 1.0f : 0.0f, n / (0.03f * static_cast<float>(r))), frames);
        const float diffG = 0.75f * sqrtf(diffusion_);

        motionDepth_.begin(motionTarget(), frames);
        const bool moving = motionDepth_.value > 0.0f || motionDepth_.target > 0.0f;

        shimmerMix_.begin(shimmer_, frames);
        const bool shimmering = shimmerMix_.value > 0.0f || shimmerMix_.target > 0.0f;
        const float shiftWindow = 0.05f * static_cast<float>(r);
        const float ratio = powf(2.0f, static_cast<float>(kShimmerIntervals[interval_]) / 12.0f);
        const float shiftStep = (1.0f - ratio) / shiftWindow;

        width_.begin(widthTarget_, frames);
        const bool narrowing = width_.value != 1.0f || width_.target != 1.0f;
        out_.begin(return_ * 0.35f, frames);

        const bool ducking = duck_ > 0.0f;
        const float duckAttack = 1.0f - expf(-1.0f / (0.002f * static_cast<float>(r)));
        const float duckRelease = 1.0f - expf(-1.0f / (0.3f * static_cast<float>(r)));

        float peak = 0.0f;
        for (int32_t i = 0; i < frames; i++) {
            float in = send[i];
            if (ducking) {
                const float a = fabsf(in);
                env_ += (a - env_) * (a > env_ ? duckAttack : duckRelease);
            }
            if (lowCutting) {
                lowCut_ += (in - lowCut_) * lowCutA;
                in -= lowCut_;
            }
            pre_[preW_] = in;
            float x = in;
            if (preActive) x = readLinear(pre_, kPreMask, preW_, preStart + preStep * static_cast<float>(i));
            preW_ = (preW_ + 1) & kPreMask;
            if (diffusing_) {
                float z = x;
                for (int s = 0; s < kDiffusers; s++) z = allpass(diff_[s], diffLen_[s], diffPos_[s], z, diffG);
                x += diffMix_.next() * (z - x);
            }
            x *= inGain.next();

            float y[kLines];
            float sum = 0.0f;
            const float depth = moving ? motionDepth_.next() : 0.0f;
            for (int k = 0; k < kLines; k++) {
                float d = lenNow_[k];
                lenNow_[k] += lenStep[k];
                if (moving) {
                    d += depth * motion_[k].s;
                    motion_[k].tick();
                }
                y[k] = readLinear(buf_[k], kLineMask, w_, d);
                sum += y[k];
            }
            // Householder: reflect about the all-ones vector. Lossless, and every line feeds every
            // other, which is what turns eight echoes into a diffuse tail.
            const float h = sum * (2.0f / kLines);
            const float mix = shimmering ? shimmerMix_.next() : 0.0f;
            float l = 0.0f;
            float rr = 0.0f;
            for (int k = 0; k < kLines; k++) {
                if (k & 1) rr += y[k]; else l += y[k];
                const float fb = (y[k] - h) * gain_[k];
                lp_[k] = fb + (lp_[k] - fb) * damping;
                float v = lp_[k];
                const int s = shifterOf(k);
                if (s >= 0) {
                    shift_[s][shiftW_] = v;
                    if (shimmering) {
                        // Two taps half a window apart, each faded out where its read wraps:
                        // between them always one whole signal, and never more than one.
                        float p1 = shiftPhase_ + 0.25f * static_cast<float>(s);
                        if (p1 >= 1.0f) p1 -= 1.0f;
                        float p2 = p1 + 0.5f;
                        if (p2 >= 1.0f) p2 -= 1.0f;
                        const float g1 = 1.0f - fabsf(2.0f * p1 - 1.0f);
                        const float shifted =
                            g1 * readLinear(shift_[s], kShiftMask, shiftW_, 1.0f + p1 * shiftWindow) +
                            (1.0f - g1) * readLinear(shift_[s], kShiftMask, shiftW_, 1.0f + p2 * shiftWindow);
                        v += mix * (shifted - v);
                    }
                }
                float next = v + ((k & 1) ? -x : x);
                // Below any audible level, and a denormal on the next pass if left; NaN lands here too.
                if (!(fabsf(next) >= 1e-20f)) next = 0.0f;
                buf_[k][w_] = next;
            }
            w_ = (w_ + 1) & kLineMask;
            shiftW_ = (shiftW_ + 1) & kShiftMask;
            if (shimmering) {
                shiftPhase_ += shiftStep;
                if (shiftPhase_ >= 1.0f) shiftPhase_ -= 1.0f;
                if (shiftPhase_ < 0.0f) shiftPhase_ += 1.0f;
            }
            if (narrowing) {
                const float wdt = width_.next();
                const float m = 0.5f * (l + rr);
                const float sd = 0.5f * (l - rr) * wdt;
                l = m + sd;
                rr = m - sd;
            }
            float g = out_.next();
            if (ducking) g /= 1.0f + duck_ * 16.0f * env_;
            l *= g;
            rr *= g;
            left[i] += l;
            right[i] += rr;
            const float a = fabsf(l) > fabsf(rr) ? fabsf(l) : fabsf(rr);
            if (a > peak) peak = a;
        }
        for (int k = 0; k < kLines; k++) {
            lenNow_[k] = baseLen_[k] * sizeNow_;
            if (moving) motion_[k].renormalise();
        }
        preNow_ = preEnd;
        diffMix_.end();
        if (diffMix_.value <= 0.0f && diffusion_ <= 0.0f) diffusing_ = false;
        motionDepth_.end();
        shimmerMix_.end();
        width_.end();
        out_.end();
        quiet_ = peak < 1e-5f;
    }
};

/**
 * The echo: a stereo tape-like delay on its own send bus, returned into both speakers and, as much
 * as asked, into the space.
 *
 * One line per side, read between samples through four points so a moving read stays bright. The
 * loop is the tape's: what is written is the send plus the feedback, through a high cut and a low
 * cut (one pole each, so a long tail darkens by repeats as tape does) and a soft saturator whose
 * small-signal gain is one — drive changes how early it bends, never how much is fed back — so a
 * feedback past one runs away into a held, saturated roar instead of to infinity.
 *
 *  - **Time** glides, never jumps: a new time, a new tempo or a turned knob is heard as the tape
 *    speeding up or slowing down, limited to a fifth either way so the swoop stays musical.
 *  - **Mode** is a pair of two-by-two matrices — what each side hears of the send, and of the
 *    other side's repeat — which is all mono, stereo and ping-pong differ by. They ramp, so a
 *    change of mode under a tail does not click.
 *  - **Spread** gives the right side up to 30 ms more, which a repeat accumulates.
 *  - **Wow** is a slow sine and a faster flutter on the read, a quarter-turn apart per side.
 *  - **Smear** is two allpasses per side inside the loop: each repeat more diffuse than the last,
 *    until repeats melt into a wash. Their delay is taken off the line's, so the time stays true.
 *  - **Freeze** takes the send off, the feedback to one, and the filters and the saturator out of
 *    the loop: what is in it holds, as long as the freeze does.
 *  - **Duck** pulls the repeats down while the send is busy and lets them up between.
 *
 * About 2 MB of line, all .bss: two seconds at 96 kHz per side.
 */
class Echo {
public:
    static constexpr int kSize = 1 << 18;
    static constexpr int kMask = kSize - 1;
    static constexpr int kSmearStages = 2;
    static constexpr int kSmearSize = 1024;

    void prepare(int32_t sampleRate) {
        init();
        sampleRate_ = sampleRate > 0 ? sampleRate : 48000;
        const int32_t r = sampleRate_;
        // Different per side so the smear decorrelates them, the same in sum so both stay in time.
        static const int smear[2][kSmearStages] = {{157, 263}, {181, 239}};
        for (int c = 0; c < 2; c++) {
            std::memset(buf_[c], 0, sizeof buf_[c]);
            int total = 0;
            for (int s = 0; s < kSmearStages; s++) {
                const int len = static_cast<int>(static_cast<int64_t>(smear[c][s]) * r / 48000);
                smearLen_[c][s] = len < 1 ? 1 : (len >= kSmearSize ? kSmearSize - 1 : len);
                smearPos_[c][s] = 0;
                total += smearLen_[c][s];
                std::memset(smear_[c][s], 0, sizeof smear_[c][s]);
            }
            smearDelay_[c] = static_cast<float>(total);
            high_[c] = 0.0f;
            low_[c] = 0.0f;
        }
        w_ = 0;
        env_ = 0.0f;
        quietFrames_ = kSize;
        wow_.start(0.55f, r, 0.0f);
        flutter_.start(6.1f, r, 1.0f);
        settle();
        prepared_ = true;
    }

    void setSeconds(float seconds) {
        init();
        seconds_ = fx_detail::clampTo(fx_detail::finiteOr(seconds, kDefaultEchoSeconds), kMinEchoSeconds, kMaxEchoSeconds);
    }

    void setFeedback(float amount) {
        init();
        feedback_ = fx_detail::clampTo(fx_detail::finiteOr(amount, kDefaultEchoFeedback), 0.0f, kMaxEchoFeedback);
    }

    /** 0 mono, 1 stereo, 2 ping-pong; anything else is ping-pong's neighbour, mono. */
    void setMode(int mode) {
        init();
        mode_ = mode >= 0 && mode < kEchoModes ? mode : 0;
    }

    void setHighCutHz(float hz) {
        init();
        highCutHz_ = fx_detail::clampTo(fx_detail::finiteOr(hz, kDefaultEchoHighCutHz), kMinEchoHighCutHz, kMaxEchoHighCutHz);
    }

    void setLowCutHz(float hz) {
        init();
        lowCutHz_ = fx_detail::clampTo(fx_detail::finiteOr(hz, kDefaultEchoLowCutHz), kMinLowCutHz, kMaxEchoLowCutHz);
    }

    void setDrive(float amount) {
        init();
        drive_ = clampUnit(amount);
    }

    void setSpread(float amount) {
        init();
        spread_ = clampUnit(amount);
    }

    void setWow(float amount) {
        init();
        wow_amount_ = clampUnit(amount);
    }

    void setSmear(float amount) {
        init();
        smear_amount_ = clampUnit(amount);
    }

    void setFreeze(bool on) {
        init();
        freeze_ = on;
    }

    void setDuck(float amount) {
        init();
        duck_ = clampUnit(amount);
    }

    void setReturnDb(float db) {
        init();
        return_ = fx_detail::dbToGain(fx_detail::clampTo(fx_detail::finiteOr(db, kDefaultReturnDb), kMinReturnDb, kMaxReturnDb));
    }

    void setToSpace(float amount) {
        init();
        toSpace_ = clampUnit(amount);
    }

    float seconds() const { return ready_ ? seconds_ : kDefaultEchoSeconds; }

    /** Whether the last call returned without working: nothing sent, and the whole line silent. */
    bool idle() const { return idleNow_; }

    /**
     * Adds the echo of [inL] and [inR] into [left] and [right], and [toSpace] of it into [spaceSend],
     * which the space reads next.
     */
    void process(const float *inL, const float *inR, float *left, float *right, float *spaceSend, int32_t frames) {
        if (!prepared_) prepare(48000);
        if (frames <= 0) return;
        bool silentIn = true;
        for (int32_t i = 0; i < frames; i++) {
            if (inL[i] != 0.0f || inR[i] != 0.0f) {
                silentIn = false;
                break;
            }
        }
        // Idle only once every sample in the line is silent, not just the ones the current time
        // reads: a time that later grows would otherwise read back something stale.
        if (silentIn && quietFrames_ >= kSize) {
            settle();
            idleNow_ = true;
            return;
        }
        idleNow_ = false;
        run(inL, inR, left, right, spaceSend, frames);
    }

private:
    float buf_[2][kSize] = {};
    float smear_[2][kSmearStages][kSmearSize] = {};
    int smearLen_[2][kSmearStages] = {};
    int smearPos_[2][kSmearStages] = {};
    float smearDelay_[2] = {};
    float delay_[2] = {};
    float high_[2] = {};
    float low_[2] = {};
    int w_ = 0;
    float env_ = 0.0f;
    float freezeNow_ = 0.0f;
    int64_t quietFrames_ = 0;
    fx_detail::Rotor wow_ = {};
    fx_detail::Rotor flutter_ = {};
    fx_detail::Ramp send_[4] = {};
    fx_detail::Ramp cross_[4] = {};
    fx_detail::Ramp feedbackNow_ = {};
    fx_detail::Ramp inGain_ = {};
    fx_detail::Ramp out_ = {};
    fx_detail::Ramp toSpaceNow_ = {};
    fx_detail::Ramp makeup_ = {};
    fx_detail::Ramp wowDepth_ = {};
    fx_detail::Ramp smearG_ = {};
    fx_detail::Ramp bend_ = {};
    fx_detail::Ramp unfiltered_ = {};

    float seconds_ = 0.0f;
    float feedback_ = 0.0f;
    int mode_ = 0;
    float highCutHz_ = 0.0f;
    float lowCutHz_ = 0.0f;
    float drive_ = 0.0f;
    float spread_ = 0.0f;
    float wow_amount_ = 0.0f;
    float smear_amount_ = 0.0f;
    bool freeze_ = false;
    float duck_ = 0.0f;
    float return_ = 0.0f;
    float toSpace_ = 0.0f;

    int32_t sampleRate_ = 0;
    bool idleNow_ = false;
    bool prepared_ = false;
    bool ready_ = false;

    int32_t rate() const { return sampleRate_ > 0 ? sampleRate_ : 48000; }

    void init() {
        if (ready_) return;
        ready_ = true;
        seconds_ = kDefaultEchoSeconds;
        feedback_ = kDefaultEchoFeedback;
        mode_ = 2;
        highCutHz_ = kDefaultEchoHighCutHz;
        lowCutHz_ = kDefaultEchoLowCutHz;
        drive_ = 0.0f;
        spread_ = 0.0f;
        wow_amount_ = 0.0f;
        smear_amount_ = 0.0f;
        freeze_ = false;
        duck_ = 0.0f;
        return_ = fx_detail::dbToGain(kDefaultReturnDb);
        toSpace_ = 0.0f;
    }

    float delayTarget(int side) const {
        const float s = seconds_ + (side == 1 ? spread_ * kMaxSpreadSeconds : 0.0f);
        return s * static_cast<float>(rate()) - smearDelay_[side];
    }

    /** What each side hears of the send (L from L, L from R, R from L, R from R), by mode. */
    void sendMatrix(float *m) const {
        static const float by[kEchoModes][4] = {{0.5f, 0.5f, 0.5f, 0.5f}, {1, 0, 0, 1}, {0.5f, 0.5f, 0, 0}};
        for (int i = 0; i < 4; i++) m[i] = by[mode_][i];
    }

    /** What each side's loop hears of the two repeats, by mode: its own, or the other's. */
    void crossMatrix(float *m) const {
        static const float by[kEchoModes][4] = {{1, 0, 0, 1}, {1, 0, 0, 1}, {0, 1, 1, 0}};
        for (int i = 0; i < 4; i++) m[i] = by[mode_][i];
    }

    /** The saturator's knee: how early it bends. Small at no drive, where it only guards the loop. */
    float bendTarget() const { return (0.1f + 4.0f * drive_ * drive_) * (1.0f - freezeNow_); }

    void settle() {
        delay_[0] = delayTarget(0);
        delay_[1] = delayTarget(1);
        freezeNow_ = freeze_ ? 1.0f : 0.0f;
        float m[4];
        sendMatrix(m);
        for (int i = 0; i < 4; i++) send_[i].snap(m[i]);
        crossMatrix(m);
        for (int i = 0; i < 4; i++) cross_[i].snap(m[i]);
        feedbackNow_.snap(feedback_ + (1.0f - feedback_) * freezeNow_);
        inGain_.snap(1.0f - freezeNow_);
        out_.snap(return_);
        toSpaceNow_.snap(toSpace_);
        makeup_.snap(1.0f + 1.5f * drive_);
        wowDepth_.snap(wow_amount_ * 0.003f * static_cast<float>(rate()));
        smearG_.snap(0.72f * smear_amount_);
        bend_.snap(bendTarget());
        unfiltered_.snap(freezeNow_);
    }

    void run(const float *inL, const float *inR, float *left, float *right, float *spaceSend, int32_t frames) {
        using namespace fx_detail;
        const int32_t r = rate();
        const float n = static_cast<float>(frames);

        freezeNow_ = approach(freezeNow_, freeze_ ? 1.0f : 0.0f, n / (0.05f * static_cast<float>(r)));
        float m[4];
        sendMatrix(m);
        for (int i = 0; i < 4; i++) send_[i].begin(m[i], frames);
        crossMatrix(m);
        for (int i = 0; i < 4; i++) cross_[i].begin(m[i], frames);
        feedbackNow_.begin(feedback_ + (1.0f - feedback_) * freezeNow_, frames);
        inGain_.begin(1.0f - freezeNow_, frames);
        out_.begin(return_, frames);
        toSpaceNow_.begin(toSpace_, frames);
        makeup_.begin(1.0f + 1.5f * drive_, frames);
        wowDepth_.begin(wow_amount_ * 0.003f * static_cast<float>(r), frames);
        smearG_.begin(0.72f * smear_amount_, frames);
        bend_.begin(bendTarget(), frames);
        unfiltered_.begin(freezeNow_, frames);

        const float target[2] = {delayTarget(0), delayTarget(1)};
        // A one-pole for the glide, and a limit on how fast it may go: a read moving at most 0.5
        // samples per sample against the write is a fifth up or an octave down at the worst.
        const float glideK = 1.0f - expf(-1.0f / (0.08f * static_cast<float>(r)));
        const float highA = highCutHz_ >= kMaxEchoHighCutHz ? 1.0f : lowPassCoefficient(highCutHz_, r);
        const float lowA = lowCutHz_ <= kMinLowCutHz ? 0.0f : lowPassCoefficient(lowCutHz_, r);
        const bool ducking = duck_ > 0.0f;
        const float duckAttack = 1.0f - expf(-1.0f / (0.002f * static_cast<float>(r)));
        const float duckRelease = 1.0f - expf(-1.0f / (0.25f * static_cast<float>(r)));
        const bool wobbling = wowDepth_.value > 0.0f || wowDepth_.target > 0.0f;

        for (int32_t i = 0; i < frames; i++) {
            const float sl = inL[i];
            const float sr = inR[i];
            if (ducking) {
                const float a = fabsf(sl) + fabsf(sr);
                env_ += (a - env_) * (a > env_ ? duckAttack : duckRelease);
            }
            const float ig = inGain_.next();
            const float xl = (send_[0].next() * sl + send_[1].next() * sr) * ig;
            const float xr = (send_[2].next() * sl + send_[3].next() * sr) * ig;

            float wobL = 0.0f;
            float wobR = 0.0f;
            const float depth = wowDepth_.next();
            if (wobbling) {
                wow_.tick();
                flutter_.tick();
                wobL = depth * (wow_.s + 0.15f * flutter_.s);
                wobR = depth * (wow_.c + 0.15f * flutter_.c);
            }
            float y[2];
            const float g = smearG_.next();
            for (int c = 0; c < 2; c++) {
                float step = (target[c] - delay_[c]) * glideK;
                if (step > 0.5f) step = 0.5f;
                if (step < -0.5f) step = -0.5f;
                delay_[c] += step;
                float d = delay_[c] + (c == 0 ? wobL : wobR);
                if (d < 2.0f) d = 2.0f;
                float v = readHermite(buf_[c], kMask, w_, d);
                for (int s = 0; s < kSmearStages; s++) v = allpass(smear_[c][s], smearLen_[c][s], smearPos_[c][s], v, g);
                y[c] = v;
            }

            const float fb = feedbackNow_.next();
            const float back[2] = {(cross_[0].next() * y[0] + cross_[1].next() * y[1]) * fb,
                                   (cross_[2].next() * y[0] + cross_[3].next() * y[1]) * fb};
            const float x[2] = {xl, xr};
            const float raw = unfiltered_.next();
            const float k = bend_.next();
            bool loud = false;
            for (int c = 0; c < 2; c++) {
                float v = x[c] + back[c];
                high_[c] += (v - high_[c]) * highA;
                low_[c] += (high_[c] - low_[c]) * lowA;
                const float filtered = high_[c] - low_[c];
                v = filtered + (v - filtered) * raw;
                v = v / (1.0f + k * fabsf(v));
                // A guard, not a sound: unreachable while the saturator bends, and where a freeze
                // has straightened it, the line can hold what it holds but not grow.
                if (!(v > -2.0f)) v = v != v ? 0.0f : -2.0f;
                if (v > 2.0f) v = 2.0f;
                if (fabsf(v) < 1e-20f) v = 0.0f;
                if (fabsf(v) > 1e-6f) loud = true;
                buf_[c][w_] = v;
            }
            w_ = (w_ + 1) & kMask;
            if (loud) quietFrames_ = 0; else if (quietFrames_ < kSize) quietFrames_++;

            float gain = makeup_.next();
            if (ducking) gain /= 1.0f + duck_ * 16.0f * env_;
            const float ol = y[0] * gain;
            const float orr = y[1] * gain;
            const float ret = out_.next();
            left[i] += ol * ret;
            right[i] += orr * ret;
            spaceSend[i] += 0.5f * (ol + orr) * toSpaceNow_.next();
        }
        if (wobbling) {
            wow_.renormalise();
            flutter_.renormalise();
        }
        for (int i = 0; i < 4; i++) {
            send_[i].end();
            cross_[i].end();
        }
        feedbackNow_.end();
        inGain_.end();
        out_.end();
        toSpaceNow_.end();
        makeup_.end();
        wowDepth_.end();
        smearG_.end();
        bend_.end();
        unfiltered_.end();
    }
};

/** Hands one setting from the UI to the effect it belongs to. The callback's half of the FX atomics. */
inline void applyFx(Space &space, Echo &echo, int id, float v) {
    switch (id) {
        case kFxSpaceDecay: space.setDecay(v); return;
        case kFxSpaceDamping: space.setDamping(v); return;
        case kFxSpaceReturn: space.setReturnDb(v); return;
        case kFxSpaceSize: space.setSize(v); return;
        case kFxSpacePredelay: space.setPredelayMs(v); return;
        case kFxSpaceDiffusion: space.setDiffusion(v); return;
        case kFxSpaceLowCut: space.setLowCutHz(v); return;
        case kFxSpaceWidth: space.setWidth(v); return;
        case kFxSpaceMotion: space.setMotion(v); return;
        case kFxSpaceShimmer: space.setShimmer(v); return;
        case kFxSpaceInterval: space.setInterval(std::isfinite(v) ? static_cast<int>(lroundf(v)) : 0); return;
        case kFxSpaceFreeze: space.setFreeze(v >= 0.5f); return;
        case kFxSpaceDuck: space.setDuck(v); return;
        case kFxEchoTime: echo.setSeconds(v); return;
        case kFxEchoFeedback: echo.setFeedback(v); return;
        case kFxEchoMode: echo.setMode(std::isfinite(v) ? static_cast<int>(lroundf(v)) : 0); return;
        case kFxEchoHighCut: echo.setHighCutHz(v); return;
        case kFxEchoLowCut: echo.setLowCutHz(v); return;
        case kFxEchoDrive: echo.setDrive(v); return;
        case kFxEchoSpread: echo.setSpread(v); return;
        case kFxEchoWow: echo.setWow(v); return;
        case kFxEchoSmear: echo.setSmear(v); return;
        case kFxEchoFreeze: echo.setFreeze(v >= 0.5f); return;
        case kFxEchoDuck: echo.setDuck(v); return;
        case kFxEchoReturn: echo.setReturnDb(v); return;
        case kFxEchoToSpace: echo.setToSpace(v); return;
        default: return;
    }
}

} // namespace kollatz

#endif // KOLLATZ_FX_H
