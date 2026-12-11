// Sixteen parts, sixteen voices, and the rules connecting them.
//
// Split out of audio_engine.cpp for exactly the reason walk.h was: nothing in this file includes
// AAudio or JNI, so src/test/cpp can compile it for the host and assert on it. What lives here is
// the part of the engine that has *rules* — which voice a note lands in, what a control does to a
// parameter, what a finished note hands back — as distinct from what lives there, which is a
// stream, a queue and a JNI surface.
//
// Everything here belongs to the audio callback and none of it is atomic. The control thread never
// touches a part or a voice; it posts an [EngineEvent] and the callback decides what that means.
// That is the invariant the whole design rests on, and it is why a stolen voice can no longer be
// corrupted by the thread that stole it.

#ifndef KOLLATZ_PARTS_H
#define KOLLATZ_PARTS_H

#include <cmath>
#include <cstdint>

#include "bodies.h"
#include "fx.h"
#include "machines.h"
#include "sources.h"
#include "wavesets.h"
#include "walk.h"

namespace kollatz {

constexpr int kMaxVoices = 16;

/** One part per MIDI channel, because a channel is the only address a note carries. */
constexpr int kParts = 16;

/**
 * Voices that have been stolen and are fading out. A steal used to cut the old note off between one
 * sample and the next, which is a click at full scale; now the note moves here and fades over
 * [kStealFadeSeconds] while its slot sounds the new one. Four is enough because a tail lasts three
 * milliseconds — more steals than that inside one fade replace the oldest tail, which is no worse
 * than what happened to every steal before.
 */
constexpr int kTails = 4;
constexpr float kStealFadeSeconds = 0.003f;

/** Per-sample smoothing of a listened-to part's level: about a millisecond at 48 kHz. */
constexpr float kListenCoef = 0.02f;

/** The pool renders in chunks of this many frames, so its scratch buffer is fixed. */
constexpr int kChunk = 128;

/**
 * Samples of the watched part's output kept for the sound display's trace: about 21 ms at 48 kHz,
 * so even a low note shows a cycle or two. **Mirrors `AudioEngine.TRACE_FRAMES`.**
 */
constexpr int kTraceFrames = 1024;

/** A follower's movement per chunk: fast up, slow down — about 3 ms and 150 ms at 48 kHz. */
constexpr float kFollowAttack = 0.6f;
constexpr float kFollowRelease = 0.04f;

/**
 * Equal-power pan is -3 dB at centre, so a centred part would come out quieter in stereo than it did
 * in mono. This puts the centre back at unity per channel.
 */
constexpr float kPanCentreGain = 1.41421356f;

static_assert((kMaxVoices & (kMaxVoices - 1)) == 0, "rotation masks assume a power of two");
static_assert((kParts & (kParts - 1)) == 0, "part masks assume a power of two");

/**
 * What a control is aiming at. **Mirrors `data/EngineParam.kt`** — the two lists must agree, and
 * `EngineParamMirrorTest` reads this file and asserts it rather than leaving it to this comment,
 * because a silent renumbering on one side would deliver a gravity value to a rate.
 */
enum : uint8_t {
    kParamLevel = 0,
    kParamRate = 1,
    kParamValueDrift = 2,
    kParamDurationDrift = 3,
    kParamGravity = 4,
    kParamDistribution = 5,
    kParamAmpRate = 6,
    kParamAmpValueDrift = 7,
    kParamFold = 8,
    kParamDecimate = 9,
    kParamModRate = 10,
    kParamModDepth = 11,
    /** Where the part sits between the speakers. CC 10, the MIDI spec's own pan. */
    kParamPan = 12,
    /** How much of the part goes to the space. CC 91, the MIDI spec's own reverb send. */
    kParamSend = 13,
    /** Which source reads Walk A (docs/voice-engines.md E9): ten zones, reaching the next note. */
    kParamSource = 14,
    /** Which body the voice plays into: three zones, reaching the next note. */
    kParamBody = 15,
    kParamBodyTune = 16,
    kParamBodyDecay = 17,
    kParamBodyDamp = 18,
    kParamBodyMix = 19,
    kParamWavesetMode = 20,
    kParamWavesetAmount = 21,
    kParamWavesetMix = 22,
    /**
     * Which drum machine the part plays instead of its source and contour (docs/drum-machines.md):
     * thirty-two zones, reaching the next note, like the source. CC 115.
     */
    kParamMachine = 23,
    /** The machine's eight controls, 24 to 31. CC 12, 13, 35, 41, 44, 45, 62 and 63. Live under LIVE controls. */
    kParamMachine0 = 24,
    /**
     * How much of the part goes to the echo, after its pan (docs/effects.md). CC 54: no Volca map,
     * pedal or 14-bit pair sends it, and the MIDI spec's echo-ish numbers (91 to 95) are taken.
     */
    kParamEcho = 32,
    kParamCount = 33,
};

/**
 * What Walk C is aiming at. **Mirrors `data/ModTarget.kt`**, and `EngineParamMirrorTest` asserts
 * it for the same reason it asserts the parameters.
 *
 * The list is D2's restriction written out. Everything here can be moved while a Walk's head is
 * running; `points` and `seed` cannot, because changing either re-derives the breakpoint list —
 * which is to say a modulator reaching them would rebuild the waveform underneath itself, once
 * per sample.
 */
enum : uint8_t {
    kModNone = 0,
    kModRate = 1,
    kModValueDrift = 2,
    kModDurationDrift = 3,
    kModGravity = 4,
    kModFold = 5,
    kModDecimate = 6,
    kModLevel = 7,
    /**
     * The body's tune, exponentially (±2 octaves at full depth), and its decay. docs/voice-engines.md
     * E6: Walk C at audio rate on a string's length is where a string stops being one. STRING follows
     * every eight samples; BANK, whose coefficients are a spectrum, per 128-frame chunk.
     */
    kModBodyTune = 8,
    kModBodyDecay = 9,
    kModWavesetAmount = 10,
    kModWavesetMix = 11,
    /**
     * A machine's decay, and its most characterful control (see `machineToneSlot`), pulled by up to
     * the whole of their range. Its pitch is [kModRate]: on a machine the rate *is* the pitch.
     * Nothing on a part with no machine.
     */
    kModMachineDecay = 12,
    kModMachineTone = 13,
    /**
     * Walk B's length, exponentially (±[kModLengthOctaves] at full depth), and its value drift. The
     * length moves the contour's head, so under strikes it is the grain size; the drift is how far
     * the contour's breakpoints wander as the head arrives at them. Nothing on a machine, which is
     * its own contour.
     */
    kModContourLength = 14,
    kModContourDrift = 15,
    /** The body's damping, followed as its tune and decay are, and its mix, per sample. */
    kModBodyDamp = 16,
    kModBodyMix = 17,
    /**
     * A machine's other five controls: slots 2 to 7 less the tone slot, in order (see
     * `machineOtherSlot`), so with the rate, decay and tone every control a machine has is reachable
     * and none twice. Pulled by up to the whole of their range, like decay and tone.
     */
    kModMachineOther1 = 18,
    kModMachineOther2 = 19,
    kModMachineOther3 = 20,
    kModMachineOther4 = 21,
    kModMachineOther5 = 22,
    kModCount = 23,
};

/** What an entry in the queue is. */
enum : uint8_t {
    kEventNote = 0,
    kEventParam = 1,
    kEventPatch = 2,
    kEventNoteOff = 3,
    kEventShape = 4,
    kEventMod = 5,
    /** A part's source and body, and the body's settings. See `VoicePool::applyVoice`. */
    kEventVoice = 6,
    kEventWaveset = 7,
    /** A part's machine and its eight controls. See `VoicePool::applyMachine`. */
    kEventMachine = 8,
    /** How much of each machine control's variation is heard, f0 to f7. See `VoicePool::applyMachineVary`. */
    kEventMachineVary = 9,
    /** Every voice sounding on a part, cut short: a choke group's other member struck. See `VoicePool::choke`. */
    kEventChoke = 10,
};

/** How long a choked voice takes to fall silent: short enough to read as a cut, long enough not to click. */
constexpr float kChokeFadeSeconds = 0.006f;

/** How far the rate target may be pulled, in octaves either way at full depth. */
constexpr float kModRateOctaves = 2.0f;

/**
 * And the contour's length. Two octaves, as for the rate, rather than the control's whole span of
 * twelve: a quarter to four times the note is already the difference between a click and a swell,
 * and a pull down the whole span would park a short note on a twenty-second contour.
 */
constexpr float kModLengthOctaves = 2.0f;

/**
 * How fast a contour may complete: twenty seconds at the bottom, five milliseconds at the top.
 *
 * Cycles of the whole list per second, not breakpoints per second, so that the control means the
 * same length of note whatever [WalkParams::points] is. That is the same derivation D3 uses for
 * pitch — `rateHz = cycles * points` — which is the point: Walk B's "note" is the envelope.
 */
constexpr float kMinAmpCycleHz = 0.05f;
constexpr float kMaxAmpCycleHz = 200.0f;

/**
 * One thing the control thread wants done, flat rather than a union.
 *
 * Six kinds share the fields: a note uses [note], [f0] and [f1] as number, pitch and velocity; a
 * note off uses [note] alone; a parameter uses [param] and [f0]; the three patch kinds use
 * everything. Flat and slightly wasteful beats a union with a tag, because the queue's correctness
 * argument is about its sequence numbers and nothing else, and a payload that can be copied with a
 * plain assignment keeps it that way.
 *
 * Notes and parameters travel the same queue on purpose, and that is what makes per-step timbre
 * work (D5). `MidiController` merges a step's parameter setup and its note into one transaction
 * buffer, so the parameter is pushed before the note and drained before it — the p-lock is in
 * force by the time the voice is struck, with nothing anywhere having been told that is the intent.
 *
 * A note off travels the same queue for the same reason, and gets the ordering free: it cannot
 * overtake the note it ends, so a gate shorter than one burst still sounds rather than being
 * cancelled before it starts.
 */
struct EngineEvent {
    uint8_t kind = kEventNote;
    uint8_t part = 0;
    uint8_t param = 0;
    uint8_t distribution = 0;
    uint8_t freeRate = 0;
    /** The MIDI note number, which is how a note off finds the voice it belongs to (D7). */
    uint8_t note = 0;
    /** Envelope mode on [kEventShape]: nonzero is SUSTAIN. */
    uint8_t sustain = 0;
    /** Where Walk C points, on [kEventMod]. One of the `kMod*` values. */
    uint8_t modTarget = kModNone;
    /** On [kEventMod]: nonzero makes each of Walk C's crossings restart the contour. */
    uint8_t strikes = 0;
    /** On [kEventShape]: nonzero is LIVE controls, zero is PER NOTE. See `Part::liveControls`. */
    uint8_t live = 1;
    /** On [kEventMod]: -1 is the part's own Walk C, 0..15 listens to that part. See `Part::modSource`. */
    int8_t modSource = -1;
    /** On [kEventVoice]: one of the `kSource*` values. */
    uint8_t source = 0;
    /** On [kEventVoice]: one of the `kBody*` values. */
    uint8_t body = 0;
    /** On [kEventMachine]: one of the `kMachine*` values, or an unbuilt zone, which is none. */
    uint8_t machine = 0;
    int32_t points = 0;
    int64_t seed = 0;
    /**
     * When the event was posted, CLOCK_MONOTONIC nanoseconds — the clock `System.nanoTime` reads on
     * Android. Stamped on the posting thread; zero means "as soon as possible". See [Timeline].
     */
    int64_t atNs = 0;
    float f0 = 0.0f;
    float f1 = 0.0f;
    float f2 = 0.0f;
    float f3 = 0.0f;
    float f4 = 0.0f;
    float f5 = 0.0f;
    float f6 = 0.0f;
    /** The eighth of a machine's controls, on [kEventMachine]; f0 to f6 carry the rest. */
    float f7 = 0.0f;
};

/**
 * Maps a normalised control to a rate, exponentially.
 *
 * **Parameters arrive as 0..1 and are mapped here, not by the sender.** A 7-bit CC and a
 * continuous gesture from the UI then travel the same path and land on the same curve, and the one
 * piece of knowledge the mapping needs — whether this part takes its rate from the note or from the
 * control — lives on this side of the queue, where the part does.
 */
inline float exponentialRate(float v, float lo, float hi) {
    return lo * powf(hi / lo, v);
}

/**
 * Reflect a signal back into range after amplifying it. The wavefolder (D2).
 *
 * Five lines, and the reason it is one of only two nonlinearities in the voice: the timbre in
 * stochastic synthesis lives in the breakpoint shape, so what belongs downstream of it is
 * something that *rewrites* that shape rather than filters it. Gain into a total reflection does
 * exactly that — the peaks come back folded, and the straight segments acquire creases where they
 * crossed the boundary.
 *
 * At zero this returns its input untouched, not merely nearly so, because the Walk is already
 * inside ±1 and unity gain leaves [walkFold] an identity. A control that has to be exactly off at
 * zero is worth more than one that is approximately off.
 */
inline float foldSample(float x, float amount) {
    if (!(amount > 0.0f)) return x;
    return walkFold(x * (1.0f + amount * 7.0f), -1.0f, 1.0f);
}

/**
 * How often the decimator latches, as a fraction of the sample rate.
 *
 * One at zero — every sample fresh, so the stage is transparent rather than subtly lossy — down
 * to a sixty-fourth, which at 48 kHz is a 750 Hz sample-and-hold. Sample rate reduction and not
 * bit reduction: the Walk's own quantisation is in *time*, in the durations of its breakpoints,
 * so holding the head's output is the aliasing that belongs to this waveform.
 */
inline float decimateStep(float amount) {
    const float a = clampUnit(amount);
    if (a == 0.0f) return 1.0f;
    return exp2f(-a * 6.0f);
}

/**
 * What an untouched part's contour is: six breakpoints completing in about a third of a second.
 *
 * The 350 ms is the length every internal note used to be, back when it was a constant in the
 * sink and there was nothing better available. It survives here as a *default* rather than a law,
 * which is the whole of what Phase 3 changes about it.
 */
inline WalkParams defaultAmpParams() {
    WalkParams p;
    p.points = 6;
    // Six breakpoints at 2.857 cycles a second.
    p.rateHz = 17.14f;
    p.valueDrift = 0.15f;
    p.durationDrift = 0.1f;
    p.distribution = DriftDistribution::UNIFORM;
    p.gravity = 0.3f;
    p.seed = 0;
    return p;
}

/**
 * What an untouched part's modulator is: four breakpoints completing six times a second.
 *
 * Inert until something points it somewhere, since the target defaults to [kModNone] — but a
 * default that is *musical* when switched on is worth more than one that is neutral, and six
 * cycles a second is the rate a vibrato lives at. It is also just below the horizon, which is the
 * side of it a modulator is normally imagined on and exactly the assumption this instrument exists
 * to let you break.
 */
/**
 * MORPH's second list: Walk A's settings under the second seed, with value drift locked (E11). Value
 * drift is MORPH's crossfade position, so it cannot also be how far either list's values wander;
 * both lists still drift in duration.
 */
inline WalkParams morphParamsFor(const WalkParams &a, int64_t morphSeed) {
    WalkParams m = a;
    m.seed = morphSeed;
    m.valueDrift = 0.0f;
    return m;
}

inline WalkParams defaultModParams() {
    WalkParams p;
    p.points = 4;
    p.rateHz = 24.0f;
    p.valueDrift = 0.2f;
    p.durationDrift = 0.1f;
    p.distribution = DriftDistribution::UNIFORM;
    p.gravity = 0.2f;
    p.seed = 0;
    return p;
}

/**
 * One channel's voice: the patch, and the drift it has accumulated.
 *
 * Mirrors `data/InternalPart.kt`.
 *
 * [walk] is the part's *living* state and is the whole of D8. A strike copies it into the voice; a
 * voice that finishes hands it back, drifted. Two notes overlapping on one part both inherit from
 * the same place and the later one to finish is the one that writes — a defined outcome rather
 * than a good one, and the alternative was a per-voice lineage nothing musical would be able to
 * hear.
 *
 * [amp] is the same thing again for Walk B, and that repetition is the design rather than a
 * shortcut: a contour is a Walk read slowly, so it drifts, persists and is handed back exactly
 * like the waveform does. The only difference between the two is [Walk::anchorAtZero], which
 * pins breakpoint zero to silence so that a note neither snaps on nor cuts off.
 */
struct Part {
    WalkParams params{};
    Walk walk{};

    /** Walk B: the amplitude contour, and the note's length. */
    WalkParams ampParams{};
    Walk amp{};

    /** Walk C: the modulator. Advanced only when [modTarget] points somewhere. */
    WalkParams modParams{};
    Walk mod{};
    uint8_t modTarget = kModNone;

    /** Bipolar. Below zero the modulation is inverted rather than reduced. */
    float modDepth = 0.0f;

    /** Walk C's crossings strike the contour. See `Voice::strikes`. */
    bool modStrikes = false;

    /**
     * What drives the modulation bus: -1 for the part's own Walk C, or 0..15 for another part's
     * loudness — the "Listener" of the Horizon design, one part moving with how loud another is.
     *
     * Read at chunk rate from [VoicePool]'s followers and smoothed per sample in the voice, so a
     * listening part lags its source by a few milliseconds, which is the sound of it listening.
     * Unipolar: silence in the source is no modulation, and the depth's sign decides which way a
     * loud source pushes. Striking stays with the part's own Walk C whichever source is chosen.
     */
    int8_t modSource = -1;

    /** Between the speakers, -1 left to 1 right. Applied at mix, so it reaches sounding notes. */
    float pan = 0.0f;

    /** How much of the part goes to the space, 0..1. Applied at mix, like [pan]. */
    float send = 0.0f;

    /** How much of the part goes to the echo, 0..1: after [pan], so the echo hears where it sits. */
    float echo = 0.0f;

    /**
     * Whether a control reaches notes already sounding (LIVE) or only the next one (PER NOTE).
     *
     * D5 copied the patch into a voice at strike, so that a per-step lock on the next step could not
     * rewrite the tail of this one. The cost was that a knob, an LFO or a mod lane did nothing to a
     * held note until it was struck again — on a drone, nothing at all. Both behaviours are
     * instruments: a mono synth's filter is LIVE, an Elektron's p-lock is PER NOTE. So it is the
     * part's choice, and LIVE is the default because a control that visibly moves and audibly does
     * not is the worse surprise.
     *
     * LIVE still leaves four things to the next note, because changing them would restructure the
     * voice rather than move it: `points` and `seed` (they re-derive a breakpoint list, D2), the
     * envelope mode (it decides what a Note Off may do) and striking (it decides when a note ends).
     * Level is live either way — it has always been a multiply in the mix loop.
     */
    bool liveControls = true;

    float level = 0.8f;
    bool freeRate = false;

    /** D7's envelope mode. False is ONE-SHOT — a drum, and what the Volca does. */
    bool sustain = false;

    float fold = 0.0f;
    float decimate = 0.0f;
    uint8_t wavesetMode = kWavesetOff;
    float wavesetAmount = 0.5f;
    float wavesetMix = 1.0f;

    /** [kParamRate] in PITCH mode, as a frequency multiplier. Two octaves either way. */
    float rateMultiplier = 1.0f;

    /**
     * What reads Walk A, and what the voice plays into (docs/voice-engines.md). WALK and NONE are
     * every part saved before either existed, and render bit-identically to the engine that saved
     * them — `checkWalkVoiceIsUnchanged` holds that.
     *
     * Both reach the next note only, under LIVE as well as PER NOTE: changing either restructures a
     * voice, and at a strike that costs nothing because the voice is new anyway (E9).
     */
    uint8_t source = kSourceWalk;
    uint8_t body = kBodyNone;

    /** The body's four settings, normalised. See [kParamBodyTune] and its neighbours. */
    float bodyTune = 0.5f;
    float bodyDecay = 0.4f;
    float bodyDamp = 0.3f;
    float bodyMix = 1.0f;

    /** MORPH's second seed: the list the waveform crossfades toward. */
    int64_t morphSeed = 1;

    /** A chaotic source's living restart point (E4), or DUST's generator. */
    Orbit orbit{};

    /** MORPH's second list, living like [walk]: drifted by every note and handed back. */
    Walk morph{};

    /**
     * The drum machine this part plays instead of its source and contour, or none
     * (docs/drum-machines.md). Stored as the zone it was set to; a zone with nothing built in it
     * plays as none, so the table can grow without renumbering a lock.
     */
    uint8_t machine = kMachineNone;
    float machineParams[kMachineParams] = {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f};

    /** Where the machine's controls have wandered to, hit by hit: its living state (M6). */
    MachineVary vary{};

    /**
     * How much of each control's wander is heard, 0 to 1: a decay that varies while the pitch holds
     * still (M6). Every control still steps at every strike; this only scales what reaches the hit.
     */
    float machineVaryDepth[kMachineParams] = {1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f};

    Part() {
        morph.retune(morphParamsFor(params, morphSeed));
        amp.anchorAtZero();
        adoptAmp(defaultAmpParams());
        // Not anchored: a modulator wants its whole bipolar range from the first sample, and
        // pinning its first breakpoint would make every note begin unmodulated.
        adoptMod(defaultModParams());
    }

    void adopt(const WalkParams &next) {
        params = next.bounded();
        walk.retune(params);
        orbit.derive(source, params.seed);
        morph.retune(morphParamsFor(params, morphSeed));
    }

    void adoptAmp(const WalkParams &next) {
        ampParams = next.bounded();
        amp.retune(ampParams);
    }

    void adoptMod(const WalkParams &next) {
        modParams = next.bounded();
        mod.retune(modParams);
    }
};

/**
 * One sounding note. Every field belongs to the callback.
 *
 * Three Walks and two nonlinearities, which is the whole voice:
 *
 *     WALK A -> FOLD -> DECIM -> (x) -> out
 *     waveform                    ^
 *                     WALK B -----+
 *                     contour
 *                     WALK C -> one of: rate, the drifts, gravity, fold, decimate, level, the
 *                     modulator  contour's length and drift, the body, the process, the machine
 *
 * There is no separate envelope generator and no separate LFO, and that absence is load-bearing.
 * A Walk spans 0.01 Hz to 96 kHz with nothing branching on where it sits, so writing either would
 * have put a mode boundary exactly where the instrument's main gesture is meant to cross freely —
 * the difference between [walk], [amp] and [mod] is a rate and a destination, and nothing else.
 *
 * **Walk C moves a note from inside it.** A voice holds a copy of its part, which [follow] refreshes
 * when the part's controls are LIVE and nothing refreshes when they are PER NOTE (D5). Either way the
 * modulator is inside the voice rather than outside it for the same reason the contour is: at 5 kHz
 * it is not a control any more, it is timbre.
 */
struct Voice {
    bool active = false;

    /** Walk A: the waveform. */
    Walk walk;
    /** The nominal increment: what the rate asks for, before [trackPitch] corrects it. */
    int64_t increment = 0;

    /**
     * Whether Walk A's cycle is a pitch that must be held. True in PITCH mode.
     *
     * The rate puts `points` *nominal* breakpoints through the head `hz` times a second, but a
     * drifting list's cycle is the sum of its durations, and that sum wanders — measured on the
     * default patch, a 440 Hz note settled six to ten semitones flat within three seconds. So a
     * pitched voice scales its increment by the ratio of the actual cycle to the nominal one:
     * the shape keeps drifting, the period does not. GENDYN's pitch normalisation, applied at
     * the read head rather than to the durations, which leaves the Walk bit-identical to the
     * Kotlin one and every saved seed's shape unchanged.
     *
     * FREE mode is left alone on purpose. There the rate is a traversal speed rather than a
     * note, and a cycle that stretches as it drifts is the instrument doing what it says.
     */
    bool trackPitch = false;
    int64_t trackedCycle = 0;
    int64_t trackedIncrement = 0;

    /** Walk B: the amplitude contour, read once per note. */
    Walk amp;
    int64_t ampIncrement = 0;

    /** Walk C: the modulator. Not advanced at all while [modTarget] is [kModNone]. */
    Walk mod;
    int64_t modIncrement = 0;
    uint8_t modTarget = kModNone;
    float modDepth = 0.0f;

    /**
     * What the modulated parameter reads when the modulator is at zero.
     *
     * Held separately because the bus writes its result into the live value, so without a base to
     * add to, a modulator would integrate its own output and walk the parameter to a rail. The
     * fold and decimate bases are [fold] and [decimateAmount]; these three are Walk A's, which the
     * bus overwrites through `Walk::setDrift`.
     */
    float baseValueDrift = 0.0f;
    float baseDurationDrift = 0.0f;
    float baseGravity = 0.0f;

    /** Walk B's value drift as the part set it, for [kModContourDrift] to add to, as above. */
    float baseAmpValueDrift = 0.0f;

    /**
     * The mod bus's pull on the contour's length, as a factor on [ampIncrement]. Exactly one unless
     * [modTarget] is [kModContourLength], so every other voice advances its contour as it always has.
     * Written by the bus after this sample's contour has moved, so it reaches the next: a sample late,
     * which no one can hear and which keeps the contour's advance where the golden vectors expect it.
     */
    float ampScale = 1.0f;

    float velocity = 0.0f;

    /** Copied at strike, like everything else except the part's level (D5). */
    float fold = 0.0f;
    float decimateAmount = 0.0f;
    WavesetVoice waveset;
    float wavesetAmount = 0.5f;
    float wavesetMix = 1.0f;

    /** Sample-and-hold state. [decimPhase] starts at one so the first sample always latches. */
    float decimStep = 1.0f;
    float decimPhase = 1.0f;
    float held = 0.0f;

    /** D7. Fixed for the life of the note, since it decides what a Note Off may do to it. */
    bool sustain = false;
    bool released = false;

    /** Parked on the last breakpoint, waiting for a Note Off. Only ever true under [sustain]. */
    bool holding = false;

    /** Which part struck this, so a retiring voice knows where to hand its drift back. */
    uint8_t part = 0;

    /** Order of striking, so the oldest note is the one stolen. */
    uint32_t serial = 0;

    /** A stolen note on its way out. See [kTails]. */
    bool fading = false;
    float fade = 1.0f;
    float fadeStep = 0.0f;

    /** Which note number, so a Note Off can find this voice and no other (D7). */
    uint8_t note = 0;

    /**
     * What reads Walk A in this voice. Fixed at strike, like `points` and `seed`: a source change
     * restructures a voice, so it waits for the next note (docs/voice-engines.md E9).
     */
    uint8_t source = kSourceWalk;

    /** Whether the part takes its rate from the note. A chaotic source restarts per cycle if so. */
    bool pitched = false;

    /** A chaotic source's state. Untouched, and never read, while [source] is WALK. */
    OrbitVoice orbit;

    /** BALL's state: the ball, and the click it is ringing. */
    BallVoice ball;

    DustVoice dust;
    BlipVoice blip;

    /** MORPH's second list, run so both complete a cycle together, and where between them it is. */
    Walk morph;
    float morphPos = 0.0f;

    /**
     * What this voice plays into, fixed at strike like [source], and its four settings, which are
     * LIVE like every other control.
     */
    uint8_t body = kBodyNone;
    float bodyTune = 0.5f;
    float bodyDecay = 0.4f;
    float bodyDamp = 0.3f;
    float bodyMix = 1.0f;
    BodyVoice bodyState;

    /** The last sample's pull on the body from the mod bus. Read per chunk by BANK. */
    float bodyTuneMod = 0.0f;
    float bodyDecayMod = 0.0f;
    float bodyDampMod = 0.0f;

    /**
     * Samples since the body was last retuned. A count kept by the voice rather than an index into
     * the caller's buffer, so when the retune lands does not depend on how the callback slices its
     * bursts — the same output in one burst or three (D9).
     */
    uint32_t bodyTick = 0;

    /**
     * The contour has ended and only the body sounds (E6). A voice with a body outlives its contour
     * and retires when the ringing has died below [kRingFloor], or after [kMaxRingSeconds].
     */
    bool ringing = false;
    int64_t ringSamples = 0;
    float ringEnv = 0.0f;
    float ringEnvDecay = 0.9995f;
    int32_t rate = 48000;

    /** The note's frequency, kept so a LIVE rate change can re-derive a pitched rate. */
    float noteHz = 0.0f;

    /** See `Part::modSource`. [listened] follows the source's level per sample, from zero at strike. */
    int8_t modSource = -1;
    float listened = 0.0f;

    /**
     * Walk C's crossings restart Walk B, so the modulator *articulates* the note.
     *
     * This is what makes the horizon audible inside one voice. Walk A below twenty crossings a
     * second is a slow movement of the output that no speaker reproduces; a Walk whose crossings
     * *strike* something is heard at every rate. Slow, it is a rhythm inside a held note; around
     * the horizon it is flutter and then grains, with the contour's length as the grain size; at
     * audio rate it is amplitude modulation, sidebands around Walk A's pitch. One control, the
     * modulator's rate, carries the sound across all of it.
     *
     * How long a struck note lasts follows the envelope mode. ONE-SHOT plays Walk C's list once —
     * one grain per breakpoint, `points` in all, a figure rather than a drone. SUSTAIN keeps striking
     * until Note Off, then lets the grain already sounding finish. Neither parks on the contour's
     * last breakpoint: the contour is a grain here, and a grain that held would not be one.
     */
    bool strikes = false;
    int strikeCount = 0;
    /** Between grains: the contour has come home to its silent breakpoint and waits there. */
    bool waiting = false;

    /**
     * A strike rewinds the contour to silence from wherever it stood, which on its own is a click
     * per grain. A one-pole follower of about 0.4 ms takes the step out without softening anything a
     * listener would call an attack. Only under [strikes]: an unstruck voice is bit-identical to one
     * built before this existed.
     */
    float ampFollow = 0.0f;
    float declick = 1.0f;

    /**
     * The drum machine this voice plays, fixed at strike like [source], or none (docs/drum-machines.md).
     * A machine is its own contour: it replaces the read of Walk A *and* Walk B, and the voice ends
     * when the machine's hit does. Everything after (waveset, fold, decimate, body, level, pan, send)
     * is shared, as it is for every source.
     */
    uint8_t machine = kMachineNone;
    MachineVoice machineState;

    /** The eight controls this hit was struck with: the part's, carried by its variation (M6). */
    float machineSet[kMachineParams] = {};
    /** The part's variation as it stood at the strike, so a LIVE control keeps this hit's offsets. */
    float machineOffset[kMachineParams] = {};
    /** What the note and the rate control make of the machine's pitch (M5). */
    float machinePitch = 1.0f;
    /**
     * The mod bus's pull on the machine's pitch (octaves) and on each of its controls; read every
     * eight samples. Only the slot the destination names is ever nonzero.
     */
    float machinePitchMod = 0.0f;
    float machineMod[kMachineParams] = {};
    uint32_t machineTick = 0;

    /** SUSTAIN's gate on a machine: a Note Off chokes the hit over a few milliseconds (M7). */
    float choke = 1.0f;
    float chokeStep = 0.0f;

    /**
     * Take this note, with both breakpoint lists already inherited from the part.
     *
     * No `reset()` here, and its absence is D8: the caller has just copied the part's living lists
     * into [walk] and [amp], so retuning adopts the new rate while leaving those lists where the
     * last note left them. Successive hits are therefore variations rather than repeats, and
     * gravity is what keeps them variations *of something* rather than a drift into weather.
     *
     * That works because `retune` re-derives a list only when `points` or `seed` changes, and
     * neither can change here — the params came from the same part the lists did. It is the same
     * property that keeps those two off the modulation bus (D2).
     *
     * [amp] is rewound rather than reset, which is the distinction the two methods exist to draw:
     * the head goes back to the start of the contour, the contour itself keeps everything it has
     * drifted.
     */
    void strike(const WalkParams &a, const WalkParams &b, const WalkParams &c, uint8_t noteNumber,
                float vel, bool sustainMode, float foldAmount, float decim, uint8_t target,
                float depth, int32_t sampleRate, bool pitched = false,
                bool strikeContour = false) {
        walk.retune(a);
        increment = Walk::incrementPerSample(walk.params().rateHz, sampleRate);
        // Only a Walk's cycle wanders. A chaotic source restarts every `points` iterations, so its
        // period is exactly the note's already (E4).
        trackPitch = pitched && (source == kSourceWalk || source == kSourceMorph);
        this->pitched = pitched;
        trackedCycle = 0;
        baseValueDrift = walk.params().valueDrift;
        baseDurationDrift = walk.params().durationDrift;
        baseGravity = walk.params().gravity;

        amp.retune(b);
        amp.rewind();
        ampIncrement = Walk::incrementPerSample(amp.params().rateHz, sampleRate);

        mod.retune(c);
        // Rewound like the contour, so a note's modulation is note-aligned and reproducible rather
        // than depending on how long ago the last one was played. A free-running modulator is the
        // other defensible answer and is what an LFO usually does; it is not available here anyway,
        // since the voice holds a copy and copies cannot be shared.
        mod.rewind();
        modIncrement = Walk::incrementPerSample(mod.params().rateHz, sampleRate);
        modTarget = target < kModCount ? target : static_cast<uint8_t>(kModNone);
        modDepth = depth;

        note = noteNumber;
        velocity = vel;
        sustain = sustainMode;
        released = false;
        holding = false;

        fading = false;
        fade = 1.0f;
        fadeStep = 0.0f;

        listened = 0.0f;

        strikes = strikeContour;
        strikeCount = 1;
        waiting = false;
        ampFollow = 0.0f;
        declick = sampleRate > 0
                      ? 1.0f - expf(-1.0f / (0.0004f * static_cast<float>(sampleRate)))
                      : 1.0f;

        fold = foldAmount;
        decimateAmount = decim;
        decimStep = decimateStep(decim);
        decimPhase = 1.0f;
        held = 0.0f;

        rate = sampleRate > 0 ? sampleRate : 48000;
        ringing = false;
        ringSamples = 0;
        ringEnv = 0.0f;
        // About a 40 ms fall between peaks: long enough not to retire on a zero crossing.
        ringEnvDecay = expf(-1.0f / (0.04f * static_cast<float>(rate)));
        baseAmpValueDrift = amp.params().valueDrift;
        releasePulls();
        bodyTick = 0;

        active = true;
    }

    /**
     * Tune the body for this note, from the settings already copied in. STRING is a length and a
     * gain; BANK reads Walk A's list, which the caller has just copied in from the part.
     */
    void tuneBody() {
        bodyState.kind = body;
        if (body == kBodyString) {
            bodyState.tuneString(noteHz, rate, (bodyTune + bodyTuneMod - 0.5f) * 2.0f * kBodyTuneOctaves,
                                 bodyDecay + bodyDecayMod, clampUnit(bodyDamp + bodyDampMod));
        } else if (body == kBodyBank) {
            bodyState.tuneBank(walk, noteHz, rate, bodyTune + bodyTuneMod * 0.5f,
                               bodyDecay + bodyDecayMod, clampUnit(bodyDamp + bodyDampMod));
        }
    }

    /**
     * Zero every pull the mod bus leaves standing between samples. At a strike, and when a LIVE
     * change points the modulator elsewhere, so a sounding note does not keep the last pull of a
     * destination it no longer has. The drifts are written into the Walks themselves, so they go
     * back to their bases; everything else is a number the next retune or sample reads.
     */
    void releasePulls() {
        bodyTuneMod = 0.0f;
        bodyDecayMod = 0.0f;
        bodyDampMod = 0.0f;
        ampScale = 1.0f;
        machinePitchMod = 0.0f;
        for (float &m : machineMod) m = 0.0f;
    }

    /** The machine slot [target] moves on this voice's machine, or -1 for a target that is not one. */
    int machineSlotOf(uint8_t target) const {
        if (target == kModMachineDecay) return 1;
        if (target == kModMachineTone) return machineToneSlot(machine);
        if (target >= kModMachineOther1 && target <= kModMachineOther5) {
            return machineOtherSlot(machine, target - kModMachineOther1);
        }
        return -1;
    }

    /** Whether a string must be retuned as the bus moves: it is pointed at the body's tuning. */
    bool retunesBody() const {
        return modTarget == kModBodyTune || modTarget == kModBodyDecay || modTarget == kModBodyDamp;
    }

    /**
     * A soft ceiling on what a body gives back: nearly transparent at ordinary levels and never past
     * four, the bound every voice keeps. Needed because a pitched source driving a string or a bank
     * tuned to the same note lines every harmonic up with a resonance, and a long decay then rings a
     * hundred times louder than the drive — a saturated string is an instrument, a clipped one is not.
     */
    static float limitBody(float y) { return y / (1.0f + fabsf(y) * 0.25f); }

    /**
     * The contour has run out. Without a body the voice retires, as it always has; with one it rings
     * on (E6). Returns whether the voice is still sounding.
     */
    bool contourEnded() {
        if (body == kBodyNone) {
            active = false;
            return false;
        }
        ringing = true;
        ringSamples = 0;
        return true;
    }

    /**
     * The player let go.
     *
     * Ignored by a ONE-SHOT voice, which is not a refusal but the definition: a drum has no
     * release stage, and the Volca throws the same message away for the same reason. Under
     * SUSTAIN it unparks the contour, which then completes into the silence breakpoint zero is
     * pinned to.
     */
    void noteOff() {
        released = true;
        holding = false;
    }

    /**
     * Bring a sounding voice up to date with its part: the LIVE half of `Part::liveControls`.
     *
     * Each Walk is retuned rather than reset, so the head keeps its place and the list keeps what it
     * has drifted — a rate sweep is continuous, not a restart per message. A Walk whose `points` or
     * `seed` has changed is left alone entirely: adopting either would re-derive the list under a
     * sounding note, which is a jump rather than a movement, and it arrives with the next strike
     * instead.
     *
     * The drift bases move with the rest, so a modulator aimed at a drift bound goes on adding to
     * the new base rather than to the one captured at strike.
     */
    void follow(const Part &p, int32_t sampleRate) {
        WalkParams a = p.params;
        if (!p.freeRate) a.rateHz = noteHz * p.rateMultiplier * static_cast<float>(a.points);
        if (source == kSourceMorph) {
            morphPos = clampUnit(a.valueDrift);
            a.valueDrift = 0.0f;
            const WalkParams m = morphParamsFor(a, p.morphSeed).bounded();
            if (m.points == morph.params().points && m.seed == morph.params().seed) morph.retune(m);
        }
        a = a.bounded();
        if (a.points == walk.params().points && a.seed == walk.params().seed) {
            walk.retune(a);
            increment = Walk::incrementPerSample(walk.params().rateHz, sampleRate);
            trackPitch = !p.freeRate && (source == kSourceWalk || source == kSourceMorph);
            pitched = !p.freeRate;
            trackedCycle = 0;
            baseValueDrift = walk.params().valueDrift;
            baseDurationDrift = walk.params().durationDrift;
            baseGravity = walk.params().gravity;
        }
        if (p.ampParams.points == amp.params().points && p.ampParams.seed == amp.params().seed) {
            amp.retune(p.ampParams);
            ampIncrement = Walk::incrementPerSample(amp.params().rateHz, sampleRate);
            baseAmpValueDrift = amp.params().valueDrift;
        }
        if (p.modParams.points == mod.params().points && p.modParams.seed == mod.params().seed) {
            mod.retune(p.modParams);
            modIncrement = Walk::incrementPerSample(mod.params().rateHz, sampleRate);
        }
        const uint8_t target = p.modTarget < kModCount ? p.modTarget : static_cast<uint8_t>(kModNone);
        if (target != modTarget) {
            // Pointed elsewhere mid-note: what the old destination was pulled to is let go. The
            // body and the machine are retuned below; the drifts are put back here.
            releasePulls();
            walk.setDrift(baseValueDrift, baseDurationDrift, baseGravity);
            amp.setDrift(baseAmpValueDrift, amp.params().durationDrift, amp.params().gravity);
            // Now, not below: a part whose machine has also changed is not reconfigured there.
            if (machine != kMachineNone) reconfigureMachine();
        }
        modTarget = target;
        modDepth = p.modDepth;
        modSource = p.modSource;
        fold = p.fold;
        decimateAmount = p.decimate;
        decimStep = decimateStep(p.decimate);
        wavesetAmount = p.wavesetAmount;
        wavesetMix = p.wavesetMix;
        // The body's kind waits for the next note; its settings do not.
        bodyTune = p.bodyTune;
        bodyDecay = p.bodyDecay;
        bodyDamp = p.bodyDamp;
        bodyMix = p.bodyMix;
        if (body != kBodyNone) tuneBody();
        // A machine's controls are live like any other; its kind waits for the next note (M3).
        if (machine != kMachineNone && p.machine == machine) {
            for (int i = 0; i < kMachineParams; i++) {
                const bool varies = i == 0 ? p.params.durationDrift > 0.0f : p.params.valueDrift > 0.0f;
                machineSet[i] = clampUnit(p.machineParams[i] + (varies ? machineOffset[i] * p.machineVaryDepth[i] : 0.0f));
            }
            machinePitch = machinePitchFor(p, noteHz);
            reconfigureMachine();
        }
    }

    /**
     * The pitch a note gives a machine: in PITCH mode the note's distance from C2, times the rate
     * control's detune; in FREE mode none, and the machine's own pitch control decides (M5).
     */
    static float machinePitchFor(const Part &p, float hz) {
        if (p.freeRate) return 1.0f;
        const float ratio = hz > 0.0f ? hz / kMachineReferenceHz : 1.0f;
        return ratio * p.rateMultiplier;
    }

    /** Hand the machine this hit's controls with the mod bus's pull on them. Coefficients only. */
    void reconfigureMachine() {
        float q[kMachineParams];
        for (int i = 0; i < kMachineParams; i++) q[i] = clampUnit(machineSet[i] + machineMod[i]);
        const float pitch = machinePitchMod != 0.0f ? machinePitch * exp2f(machinePitchMod * kModRateOctaves)
                                                    : machinePitch;
        machineState.configure(q, pitch);
    }

    /** Whether a crossing of Walk C may start another grain. */
    bool mayStrike() const {
        return sustain ? !released : strikeCount < mod.params().points;
    }

    /**
     * Walk A's increment for this sample: the nominal one, or under [trackPitch] the one that
     * makes the list's actual cycle last one period of the note.
     *
     * The cycle only changes at a crossing, so the division is redone only when it has — one
     * integer compare per sample otherwise.
     */
    int64_t waveIncrement() {
        if (!trackPitch) return increment;
        const int64_t cycle = walk.cycleUnits();
        if (cycle != trackedCycle) {
            trackedCycle = cycle;
            const double nominal = static_cast<double>(walk.params().points) *
                                   static_cast<double>(walk_limits::UNITS_PER_POINT);
            trackedIncrement = static_cast<int64_t>(
                std::floor(static_cast<double>(increment) * static_cast<double>(cycle) / nominal +
                           0.5));
        }
        return trackedIncrement;
    }

    /**
     * Adds this voice into [out], and retires itself when its contour has run out.
     *
     * The note ends when Walk B returns to breakpoint zero, not when a timer expires. Since that
     * breakpoint is anchored at silence, retiring there is inaudible — which is what lets the
     * length be a *shape* rather than a fade applied to one.
     */
    void render(float *out, int32_t frames, float level, const float *followers = nullptr) {
        // A machine is its own source and contour, so its loop is its own; the Walk's below is
        // untouched by it, which keeps `checkWalkVoiceIsUnchanged` true.
        if (machine != kMachineNone) {
            renderMachine(out, frames, level, followers);
            return;
        }
        const float heard = (modSource >= 0 && followers) ? followers[modSource & (kParts - 1)] : 0.0f;
        for (int32_t i = 0; i < frames; i++) {
            if (fading) {
                fade -= fadeStep;
                if (fade <= 0.0f) {
                    active = false;
                    return;
                }
            }
            if (!ringing) {
                if (waiting && !mayStrike()) {
                    // Released, or out of breakpoints, while silent between grains.
                    if (!contourEnded()) return;
                } else if (!holding && !waiting) {
                    bool wrapped = false;
                    const int points = amp.params().points;
                    // Scaled only while the bus is on the contour's length: an exact one otherwise.
                    const int64_t ampStep = ampScale == 1.0f
                                                ? ampIncrement
                                                : static_cast<int64_t>(static_cast<double>(ampIncrement) *
                                                                       static_cast<double>(ampScale));
                    amp.advance(ampStep, [&](int idx, float) {
                        if (idx == 0) {
                            wrapped = true;
                        } else if (idx + 1 >= points && sustain && !released && !strikes) {
                            holding = true;
                        }
                    });
                    if (wrapped) {
                        if (!strikes || !mayStrike()) {
                            if (!contourEnded()) return;
                        } else {
                            waiting = true;
                        }
                    }
                }
            }
            if (body != kBodyNone) {
                // A bank's resonances follow Walk A's drifting list, and its modulation, every 128
                // samples (E8); a string follows a modulator on its tune or decay every eight.
                const uint32_t tick = bodyTick++;
                if (body == kBodyBank ? (tick & 127) == 0 : ((tick & 7) == 0 && retunesBody())) {
                    tuneBody();
                }
            }
            if (ringing) {
                // Only the body now, undriven, until it has died away (E6). No modulation: the
                // note has ended, and what is left is the object it struck.
                const float w = limitBody(bodyState.process(0.0f)) * bodyMix;
                const float a = fabsf(w);
                ringEnv = a > ringEnv ? a : ringEnv * ringEnvDecay;
                out[i] += w * level * (fading ? fade : 1.0f);
                if (ringEnv < kRingFloor ||
                    ++ringSamples > static_cast<int64_t>(kMaxRingSeconds * static_cast<float>(rate))) {
                    active = false;
                    return;
                }
                continue;
            }

            // --- the modulation bus ---
            //
            // One destination at a time, so at most one of these costs is ever paid, and a part
            // with nothing pointed anywhere does not advance a third Walk at all. That is what
            // keeps the default free, which matters more here than anywhere else in the voice:
            // sixteen voices reading a third list per sample is the largest single cost the engine
            // can incur, and nobody should pay it for a modulator set to nothing.
            int64_t inc = waveIncrement();
            float morphNow = morphPos;
            float foldNow = fold;
            float wavesetAmountNow = wavesetAmount;
            float wavesetMixNow = wavesetMix;
            float step = decimStep;
            float levelNow = level;
            float bodyMixNow = bodyMix;
            if (strikes) {
                bool crossed = false;
                mod.advance(modIncrement, [&](int, float) { crossed = true; });
                if (crossed && mayStrike()) {
                    amp.rewind();
                    waiting = false;
                    strikeCount++;
                }
            }
            if (modTarget != kModNone) {
                float raw;
                if (modSource >= 0) {
                    // About a millisecond to follow: fast enough to be heard as listening,
                    // slow enough that a follower stepping once per chunk does not zipper.
                    listened += (heard - listened) * kListenCoef;
                    raw = listened;
                } else {
                    if (!strikes) mod.advance(modIncrement);
                    raw = mod.value();
                }
                const float m = raw * modDepth;
                switch (modTarget) {
                    case kModRate:
                        // Exponential, because pitch is: a linear pull on a rate is a lopsided
                        // vibrato that goes further up than down.
                        inc = static_cast<int64_t>(static_cast<double>(inc) *
                                                   static_cast<double>(exp2f(m * kModRateOctaves)));
                        break;
                    case kModValueDrift:
                        // On MORPH, value drift is the crossfade (E11), not how far values wander.
                        if (source == kSourceMorph) {
                            morphNow = clampUnit(morphPos + m);
                        } else {
                            walk.setDrift(baseValueDrift + m, baseDurationDrift, baseGravity);
                        }
                        break;
                    case kModDurationDrift:
                        walk.setDrift(baseValueDrift, baseDurationDrift + m, baseGravity);
                        break;
                    case kModGravity:
                        walk.setDrift(baseValueDrift, baseDurationDrift, baseGravity + m);
                        break;
                    case kModFold:
                        foldNow = clampUnit(fold + m);
                        break;
                    case kModDecimate:
                        step = decimateStep(decimateAmount + m);
                        break;
                    case kModWavesetAmount:
                        wavesetAmountNow = clampUnit(wavesetAmount + m);
                        break;
                    case kModWavesetMix:
                        wavesetMixNow = clampUnit(wavesetMix + m);
                        break;
                    case kModLevel:
                        levelNow = clampUnit(level + m);
                        break;
                    case kModBodyTune:
                        // Read at the next retune: every eight samples on a string — fast enough to
                        // be heard as FM on it, cheap enough not to cost a pow and an atan per sample.
                        bodyTuneMod = m;
                        break;
                    case kModBodyDecay:
                        bodyDecayMod = m;
                        break;
                    case kModBodyDamp:
                        bodyDampMod = m;
                        break;
                    case kModBodyMix:
                        bodyMixNow = clampUnit(bodyMix + m);
                        break;
                    case kModContourLength:
                        // Exponential, as the length control is; read by the next sample's advance.
                        ampScale = exp2f(m * kModLengthOctaves);
                        break;
                    case kModContourDrift:
                        amp.setDrift(baseAmpValueDrift + m, amp.params().durationDrift, amp.params().gravity);
                        break;
                    default:
                        // The machine's destinations: nothing here, where no machine plays.
                        break;
                }
            }

            // Advance, then read: the same order the golden vectors were recorded in, so the
            // waveform this produces is the one src/test/cpp asserts against.
            //
            // The one line a source replaces (docs/voice-engines.md E1). Everything above and below
            // it is shared, which is how every source inherits the horizon, the mod bus and strikes.
            float raw;
            if (source == kSourceWalk) {
                walk.advance(inc);
                raw = walk.value();
            } else if (source == kSourceBall) {
                // Walk A is BALL's floor, so it moves as it always would (E1, E10).
                walk.advance(inc);
                raw = ball.next(walk.value(), walk.params(), rate);
            } else if (source == kSourceMorph) {
                // Both lists complete a cycle together, whatever their durations have drifted to, so
                // the crossfade is between two shapes of one period rather than two periods.
                walk.advance(inc);
                const int64_t ca = walk.cycleUnits();
                const int64_t cb = morph.cycleUnits();
                morph.advance(ca > 0 ? static_cast<int64_t>(static_cast<double>(inc) *
                                                            static_cast<double>(cb) /
                                                            static_cast<double>(ca))
                                     : inc);
                const float va = walk.value();
                raw = va + (morph.value() - va) * morphNow;
            } else if (source == kSourceDust || source == kSourceBlip) {
                if (body == kBodyBank) walk.advance(inc);
                raw = source == kSourceDust ? dust.next(inc, walk.params())
                                            : blip.next(inc, walk.params());
            } else {
                // Walk A still moves when something reads its list as data — a bank's spectrum —
                // and costs nothing when nothing does (E1).
                if (body == kBodyBank) walk.advance(inc);
                raw = orbit.next(inc, source, walk.params(), pitched);
            }
            float s = foldSample(waveset.next(raw, wavesetAmountNow, wavesetMixNow), foldNow);

            // Latch before advancing the phase, so a step of exactly one — decimate at zero —
            // refreshes the held sample every frame and the stage disappears.
            if (decimPhase >= 1.0f) {
                decimPhase -= 1.0f;
                held = s;
            }
            decimPhase += step;
            s = held;

            float contour = fabsf(amp.value());
            if (strikes) {
                ampFollow += (contour - ampFollow) * declick;
                contour = ampFollow;
            }
            if (body == kBodyNone) {
                out[i] += s * contour * velocity * levelNow * (fading ? fade : 1.0f);
            } else {
                // The contour shapes what strikes the body; the body makes the tail (E6).
                const float x = s * contour * velocity;
                const float y = limitBody(bodyState.process(x)) * bodyMixNow;
                const float w = x * (1.0f - bodyMixNow) + y;
                // What will be left when the contour ends is the body's share alone, so that is what
                // decides how long the voice rings — a body mixed out entirely retires on the contour.
                const float a = fabsf(y);
                ringEnv = a > ringEnv ? a : ringEnv * ringEnvDecay;
                out[i] += w * levelNow * (fading ? fade : 1.0f);
            }
        }
    }

    /**
     * [render] for a voice playing a drum machine (docs/drum-machines.md).
     *
     * The machine stands where the source and the contour stood. The rest of the voice is the same
     * machinery in the same order: Walk C strikes (each crossing re-strikes the machine, so the
     * modulator's rate carries a hit from a roll through a buzz to a tone), the mod bus, the
     * waveset, fold and decimate, the body, and the part's level.
     */
    void renderMachine(float *out, int32_t frames, float level, const float *followers) {
        const float heard = (modSource >= 0 && followers) ? followers[modSource & (kParts - 1)] : 0.0f;
        for (int32_t i = 0; i < frames; i++) {
            if (fading) {
                fade -= fadeStep;
                if (fade <= 0.0f) {
                    active = false;
                    return;
                }
            }
            if (body != kBodyNone) {
                const uint32_t tick = bodyTick++;
                if (body == kBodyBank ? (tick & 127) == 0 : ((tick & 7) == 0 && retunesBody())) {
                    tuneBody();
                }
            }
            if (ringing) {
                const float w = limitBody(bodyState.process(0.0f)) * bodyMix;
                const float a = fabsf(w);
                ringEnv = a > ringEnv ? a : ringEnv * ringEnvDecay;
                out[i] += w * level * (fading ? fade : 1.0f);
                if (ringEnv < kRingFloor ||
                    ++ringSamples > static_cast<int64_t>(kMaxRingSeconds * static_cast<float>(rate))) {
                    active = false;
                    return;
                }
                continue;
            }

            if (strikes) {
                bool crossed = false;
                mod.advance(modIncrement, [&](int, float) { crossed = true; });
                if (crossed && mayStrike()) {
                    machineState.trigger();
                    waiting = false;
                    strikeCount++;
                }
            }

            float foldNow = fold;
            float wavesetAmountNow = wavesetAmount;
            float wavesetMixNow = wavesetMix;
            float step = decimStep;
            float levelNow = level;
            float bodyMixNow = bodyMix;
            if (modTarget != kModNone) {
                float raw;
                if (modSource >= 0) {
                    listened += (heard - listened) * kListenCoef;
                    raw = listened;
                } else {
                    if (!strikes) mod.advance(modIncrement);
                    raw = mod.value();
                }
                const float m = raw * modDepth;
                bool moved = false;
                switch (modTarget) {
                    case kModRate:
                        machinePitchMod = m;
                        moved = true;
                        break;
                    case kModMachineDecay:
                    case kModMachineTone:
                    case kModMachineOther1:
                    case kModMachineOther2:
                    case kModMachineOther3:
                    case kModMachineOther4:
                    case kModMachineOther5:
                        machineMod[machineSlotOf(modTarget)] = m;
                        moved = true;
                        break;
                    case kModFold:
                        foldNow = clampUnit(fold + m);
                        break;
                    case kModDecimate:
                        step = decimateStep(decimateAmount + m);
                        break;
                    case kModWavesetAmount:
                        wavesetAmountNow = clampUnit(wavesetAmount + m);
                        break;
                    case kModWavesetMix:
                        wavesetMixNow = clampUnit(wavesetMix + m);
                        break;
                    case kModLevel:
                        levelNow = clampUnit(level + m);
                        break;
                    case kModBodyTune:
                        bodyTuneMod = m;
                        break;
                    case kModBodyDecay:
                        bodyDecayMod = m;
                        break;
                    case kModBodyDamp:
                        bodyDampMod = m;
                        break;
                    case kModBodyMix:
                        bodyMixNow = clampUnit(bodyMix + m);
                        break;
                    default:
                        // The three drift destinations reach Walk A, which only a bank reads here.
                        // The contour's two reach nothing: a machine is its own contour.
                        if (modTarget == kModValueDrift) walk.setDrift(baseValueDrift + m, baseDurationDrift, baseGravity);
                        if (modTarget == kModDurationDrift) walk.setDrift(baseValueDrift, baseDurationDrift + m, baseGravity);
                        if (modTarget == kModGravity) walk.setDrift(baseValueDrift, baseDurationDrift, baseGravity + m);
                        break;
                }
                // Every eight samples on the voice's own count, like a string's retune: fast enough
                // to be heard as FM on a drum, cheap enough to cost a few `exp`s rather than a few
                // hundred per sample, and independent of how the callback slices its bursts (D9).
                if (moved && (machineTick++ & 7u) == 0) reconfigureMachine();
            }

            // A bank reads Walk A's list as its spectrum, so the list goes on drifting (E8).
            if (body == kBodyBank) walk.advance(waveIncrement());

            const float raw = machineState.next();
            float s = foldSample(waveset.next(raw, wavesetAmountNow, wavesetMixNow), foldNow);
            if (decimPhase >= 1.0f) {
                decimPhase -= 1.0f;
                held = s;
            }
            decimPhase += step;
            s = held;

            // SUSTAIN gates a machine: Note Off chokes the hit (M7). Not while striking, where the
            // release ends the figure instead and the hit sounding is let finish, as a grain is.
            if (sustain && released && !strikes) {
                choke -= chokeStep;
                if (choke < 0.0f) choke = 0.0f;
            }
            const float x = s * velocity * choke;
            if (body == kBodyNone) {
                out[i] += x * levelNow * (fading ? fade : 1.0f);
            } else {
                const float y = limitBody(bodyState.process(x)) * bodyMixNow;
                const float w = x * (1.0f - bodyMixNow) + y;
                const float a = fabsf(y);
                ringEnv = a > ringEnv ? a : ringEnv * ringEnvDecay;
                out[i] += w * levelNow * (fading ? fade : 1.0f);
            }

            if (machineState.done() || choke <= 0.0f) {
                if (strikes && mayStrike() && choke > 0.0f) {
                    // Silent until Walk C's next crossing strikes it again: the first to be stolen.
                    waiting = true;
                } else if (!contourEnded()) {
                    return;
                }
            }
        }
    }
};

/**
 * A picture of one part's three Walks, for the UI to draw. Flat floats so it crosses JNI as one array.
 *
 *     [0] 1 if a voice on the part is sounding (the picture is that voice), 0 if it is the part at rest
 *     [1] voices sounding on the part
 *     then for each of A, B, C at 2 + w * kSnapshotWalkFloats:
 *       points, head index, head fraction through its breakpoint, the Walk's current output,
 *       values[64], origins[64], durations[64] (in nominal breakpoints, so 1.0 is undrifted)
 *
 * **Mirrors `audio/WalkSnapshot.kt`.** What gravity pulls toward is the origin, so drawing both is
 * what makes drift and gravity visible rather than described.
 */
constexpr int kSnapshotWalkFloats = 4 + 3 * walk_limits::MAX_POINTS;
constexpr int kSnapshotFloats = 2 + 3 * kSnapshotWalkFloats;

inline void writeWalkSnapshot(const Walk &w, float *out) {
    const int n = w.params().points;
    out[0] = static_cast<float>(n);
    out[1] = static_cast<float>(w.currentIndex());
    const int64_t d = w.currentDurationUnits();
    out[2] = d > 0 ? static_cast<float>(static_cast<double>(w.currentOffsetUnits()) /
                                        static_cast<double>(d))
                   : 0.0f;
    out[3] = w.value();
    float *values = out + 4;
    float *origins = values + walk_limits::MAX_POINTS;
    float *durations = origins + walk_limits::MAX_POINTS;
    for (int i = 0; i < walk_limits::MAX_POINTS; i++) {
        const bool live = i < n;
        values[i] = live ? w.valueAt(i) : 0.0f;
        origins[i] = live ? w.originAt(i) : 0.0f;
        durations[i] = live ? static_cast<float>(static_cast<double>(w.durationAt(i)) /
                                                 static_cast<double>(walk_limits::UNITS_PER_POINT))
                            : 0.0f;
    }
}

/**
 * The parts, the voices, and every rule about how an event reaches sound.
 *
 * A type rather than a set of globals so that a test can stand one up, drive it and read it back —
 * which is the only way the interesting claims in Phases 1 and 2 get checked at all, since the
 * stream around it cannot run on a build machine.
 */
class VoicePool {
public:
    /** Builds the machines' sine table now, so the first machine note does not pay for it. */
    VoicePool() { machine_detail::sineTable(); }

    /**
     * Applies one event.
     *
     * A note allocates; a parameter moves one field; a patch replaces a part. The caller decides
     * whether a note is still wanted — panic is a property of the stream, not of the pool.
     */
    void handle(const EngineEvent &e, int32_t sampleRate) {
        switch (e.kind) {
            case kEventNote:
                allocate(e.part, e.note, e.f0, e.f1, sampleRate);
                break;
            case kEventNoteOff:
                release(e.part, e.note);
                break;
            case kEventChoke:
                choke(e.part, sampleRate);
                break;
            case kEventParam:
                applyParam(e.part, e.param, e.f0);
                followPart(e.part, sampleRate);
                break;
            case kEventPatch:
                applyPatch(e);
                followPart(e.part, sampleRate);
                break;
            case kEventShape:
                applyShape(e);
                followPart(e.part, sampleRate);
                break;
            case kEventMod:
                applyMod(e);
                followPart(e.part, sampleRate);
                break;
            case kEventWaveset: {
                Part &p = parts_[e.part & (kParts - 1)];
                p.wavesetMode = e.param < kWavesetCount ? e.param : static_cast<uint8_t>(kWavesetOff);
                p.wavesetAmount = WavesetVoice::unit(e.f0);
                p.wavesetMix = WavesetVoice::unit(e.f1);
                followPart(e.part, sampleRate);
                break;
            }
            case kEventVoice:
                // No follow: source and body wait for the next note under LIVE too (E9).
                applyVoice(e);
                break;
            case kEventMachine:
                // The kind waits for the next note; the controls follow under LIVE.
                applyMachine(e);
                followPart(e.part, sampleRate);
                break;
            case kEventMachineVary:
                // Like the controls: under LIVE the sounding hit hears the new depth at once.
                applyMachineVary(e);
                followPart(e.part, sampleRate);
                break;
            default:
                break;
        }
    }

    /**
     * Sums every sounding voice into [out], applying each one's part level.
     *
     * The write-back at the end is D8, and it hands back all three lists: the waveform's, the
     * contour's and the modulator's, so the next note on that part starts where this one left off
     * in shape and movement as well as in timbre. A voice that was *stolen* never reaches it — it goes straight back to active
     * under a new note — which is right: its note was cut off and its drift goes with it.
     */
    /**
     * Sums every sounding voice into [out], mono and at each part's level — no pan, no send.
     *
     * What the tests and the renderer's mono scenes hear, and numerically what the engine played
     * before it was stereo: each voice is rendered into a zeroed scratch and added, and adding a
     * value to zero is exact.
     */
    void render(float *out, int32_t frames) {
        renderWith(frames, [&](int, const float *voice, int32_t at, int32_t n) {
            for (int32_t i = 0; i < n; i++) out[at + i] += voice[i];
        });
    }

    /**
     * Sums every sounding voice into [left] and [right] by its part's pan, and into [send] by its
     * part's send. Equal-power pan, so a part moved across the field keeps its loudness.
     */
    void renderStereo(float *left, float *right, float *send, int32_t frames) {
        renderStereo(left, right, send, nullptr, nullptr, frames);
    }

    /**
     * The same, and into the echo's two sides by each part's echo send, after its pan. Null echo
     * buses are none, which is what every test written before the echo renders through.
     */
    void renderStereo(float *left, float *right, float *send, float *echoL, float *echoR, int32_t frames) {
        float gl[kParts];
        float gr[kParts];
        for (int k = 0; k < kParts; k++) {
            const float theta = (parts_[k].pan + 1.0f) * 0.25f * static_cast<float>(walk_limits::PI);
            gl[k] = cosf(theta) * kPanCentreGain;
            gr[k] = sinf(theta) * kPanCentreGain;
        }
        renderWith(frames, [&](int part, const float *voice, int32_t at, int32_t n) {
            const float l = gl[part];
            const float r = gr[part];
            const float sendGain = parts_[part].send;
            for (int32_t i = 0; i < n; i++) {
                left[at + i] += voice[i] * l;
                right[at + i] += voice[i] * r;
                send[at + i] += voice[i] * sendGain;
            }
            const float echo = parts_[part].echo;
            if (echoL == nullptr || echo == 0.0f) return;
            const float el = l * echo;
            const float er = r * echo;
            for (int32_t i = 0; i < n; i++) {
                echoL[at + i] += voice[i] * el;
                echoR[at + i] += voice[i] * er;
            }
        });
    }

    /** How loud each part was over the last chunk, 0..1. What a listening part hears. */
    const float *followers() const { return follow_; }

    /**
     * The loudest sample of each part's output since [clearPeaks]: the sum of its voices, at its
     * level and before pan, so what its fader governs. Above 1 the part alone is over full scale.
     * For the mix meters, which the callback copies out and clears after every burst.
     */
    const float *peaks() const { return peaks_; }
    void clearPeaks() {
        for (float &p : peaks_) p = 0.0f;
    }

    /**
     * Keep [trace] filled with [part]'s output, or stop with -1. A change of part starts the trace
     * over in silence rather than splicing one part's sound onto another's.
     */
    void setTracePart(int part) {
        const int next = part < 0 ? -1 : (part & (kParts - 1));
        if (next == tracePart_) return;
        tracePart_ = next;
        for (float &t : trace_) t = 0.0f;
        traceAt_ = 0;
    }

    /** The traced part's last [kTraceFrames] samples into [out], oldest first. */
    void copyTrace(float *out) const {
        for (int i = 0; i < kTraceFrames; i++) out[i] = trace_[(traceAt_ + i) % kTraceFrames];
    }

    /**
     * Drops every sounding voice. The pool's half of PANIC.
     *
     * No write-back: a panicked voice hands nothing to its part. The drift it accumulated belongs
     * to a note the player has just cancelled.
     */
    void silence() {
        for (auto &v : voices_) v.active = false;
        for (auto &t : tails_) t.active = false;
        for (float &f : follow_) f = 0.0f;
    }

    /** How many voices are sounding. For the tests and the debug probe; not the callback. */
    int activeVoices() const {
        int n = 0;
        for (const auto &v : voices_) {
            if (v.active) n++;
        }
        return n;
    }

    const Part &part(int i) const { return parts_[i & (kParts - 1)]; }
    const Voice &voice(int i) const { return voices_[i & (kMaxVoices - 1)]; }

    /**
     * Writes [partIndex]'s three Walks into [out] (kSnapshotFloats long): the newest voice sounding
     * on the part, heads and all, or the part's own resting lists when nothing is. Callback-safe —
     * no allocation — because the callback is the only thread allowed to read a voice.
     */
    void snapshot(uint8_t partIndex, float *out) const {
        const uint8_t idx = static_cast<uint8_t>(partIndex & (kParts - 1));
        const Voice *newest = nullptr;
        int sounding = 0;
        for (const auto &v : voices_) {
            if (!v.active || v.part != idx) continue;
            sounding++;
            if (!newest || static_cast<int32_t>(v.serial - newest->serial) > 0) newest = &v;
        }
        out[0] = newest ? 1.0f : 0.0f;
        out[1] = static_cast<float>(sounding);
        const Part &p = parts_[idx];
        writeWalkSnapshot(newest ? newest->walk : p.walk, out + 2);
        writeWalkSnapshot(newest ? newest->amp : p.amp, out + 2 + kSnapshotWalkFloats);
        writeWalkSnapshot(newest ? newest->mod : p.mod, out + 2 + 2 * kSnapshotWalkFloats);
    }

    /** Stolen notes still fading. For the tests; not the callback. */
    int fadingTails() const {
        int n = 0;
        for (const auto &t : tails_) {
            if (t.active) n++;
        }
        return n;
    }

private:

    /**
     * Finds a voice for a note.
     *
     * A trigger is never refused, it displaces — what a drum machine does and what the sequencer
     * assumes. When every voice is busy the victim is the one losing least: a struck voice silent
     * between grains first, then a released one finishing its contour, then the oldest. It used to
     * be plain rotation, which could take the note struck a moment ago.
     *
     * The victim is not cut off. It is copied into a tail and faded over three milliseconds (see
     * [kTails]); a cut at full scale is a click on every steal, and sixteen busy voices is an
     * ordinary amount for this instrument. A tail hands nothing back to its part, as before: its note
     * was cancelled, and its drift goes with it.
     */
    Voice &pick(int32_t sampleRate) {
        for (auto &v : voices_) {
            if (!v.active) return v;
        }
        Voice *victim = &voices_[0];
        int bestRank = 3;
        for (auto &v : voices_) {
            // A voice ringing out its body is losing as little as one silent between grains (E6).
            const int rank = (v.waiting || v.ringing) ? 0 : (v.released ? 1 : 2);
            if (rank < bestRank ||
                (rank == bestRank && static_cast<int32_t>(v.serial - victim->serial) < 0)) {
                victim = &v;
                bestRank = rank;
            }
        }
        Voice *tail = &tails_[0];
        for (auto &t : tails_) {
            if (!t.active) {
                tail = &t;
                break;
            }
            if (t.fade < tail->fade) tail = &t;
        }
        *tail = *victim;
        // A victim already fading (choked) carries on from where it is rather than jumping back up.
        const bool wasFading = victim->fading;
        tail->fading = true;
        tail->fade = wasFading ? victim->fade : 1.0f;
        tail->fadeStep = sampleRate > 0
                             ? 1.0f / (kStealFadeSeconds * static_cast<float>(sampleRate))
                             : 1.0f;
        return *victim;
    }

    /**
     * Sounds a note on a part.
     *
     * Two things happen here that are the whole of Phase 2. The patch is *copied* out of the part
     * rather than referenced, so a control moving afterwards cannot reach back into a sounding
     * note (D5); and the part's living breakpoint list is copied with it, so this note continues
     * where the last one on this part stopped (D8).
     *
     * Pitch is D3: a Walk's cycle is `rateHz / points`, so traversing the list at `hz * points`
     * breakpoints a second completes `hz` times a second and the note is in tune. `bounded()`
     * inside `retune` enforces the ceiling, so the top of the keyboard flattens against
     * `MAX_RATE_HZ / points` rather than running away. In FREE mode none of that applies — the
     * note is a trigger and the rate is wherever the control left it.
     */
    /** Hands a part's new state to its sounding voices, when the part's controls are LIVE. */
    void followPart(uint8_t partIndex, int32_t sampleRate) {
        const uint8_t idx = static_cast<uint8_t>(partIndex & (kParts - 1));
        const Part &p = parts_[idx];
        if (!p.liveControls) return;
        for (auto &v : voices_) {
            if (v.active && v.part == idx) v.follow(p, sampleRate);
        }
    }

    void allocate(uint8_t partIndex, uint8_t note, float hz, float velocity, int32_t sampleRate) {
        Part &p = parts_[partIndex & (kParts - 1)];
        WalkParams params = p.params;
        if (!p.freeRate) {
            params.rateHz = hz * p.rateMultiplier * static_cast<float>(params.points);
        }
        const uint8_t machine = isBuiltMachine(p.machine) ? p.machine : static_cast<uint8_t>(kMachineNone);
        // A machine plays instead of the source, so the source is neither struck nor handed back:
        // a chaotic part's restart point stays where its last real note left it.
        const uint8_t source = machine != kMachineNone ? static_cast<uint8_t>(kSourceWalk)
                               : isBuiltSource(p.source) ? p.source
                                                         : static_cast<uint8_t>(kSourceWalk);
        if (source == kSourceMorph) params.valueDrift = 0.0f;
        Voice &v = pick(sampleRate);
        v.part = static_cast<uint8_t>(partIndex & (kParts - 1));
        v.serial = ++serial_;
        v.modSource = p.modSource;
        v.noteHz = hz;
        v.walk = p.walk;
        v.amp = p.amp;
        v.mod = p.mod;
        v.source = source;
        if (usesOrbitMemory(v.source)) {
            // Idempotent, and here as well as in `adopt` so that a restart point handed back by a
            // voice from before a source or seed change is never what the next note starts from.
            p.orbit.derive(v.source, p.params.seed);
            if (v.source == kSourceDust) {
                v.dust.strike(p.orbit, sampleRate);
            } else {
                v.orbit.strike(p.orbit, v.source, params);
            }
        }
        v.strike(params, p.ampParams, p.modParams, note, velocity, p.sustain, p.fold, p.decimate,
                 p.modTarget, p.modDepth, sampleRate, !p.freeRate, p.modStrikes);
        if (v.source == kSourceBall) v.ball.strike(v.walk.value() * v.walk.params().durationDrift, sampleRate);
        if (v.source == kSourceBlip) v.blip.strike();
        if (v.source == kSourceMorph) {
            // Both lists from the top, so they start a note in phase.
            v.morph = p.morph;
            v.morph.retune(morphParamsFor(params, p.morphSeed));
            v.walk.rewind();
            v.morph.rewind();
            v.morphPos = clampUnit(p.params.valueDrift);
        }
        v.waveset.strike(p.wavesetMode, sampleRate);
        v.wavesetAmount = p.wavesetAmount;
        v.wavesetMix = p.wavesetMix;
        v.body = p.body < kBodyCount ? p.body : static_cast<uint8_t>(kBodyNone);
        v.bodyTune = p.bodyTune;
        v.bodyDecay = p.bodyDecay;
        v.bodyDamp = p.bodyDamp;
        v.bodyMix = p.bodyMix;
        if (v.body != kBodyNone) {
            v.bodyState.clear();
            v.tuneBody();
        }
        v.machine = machine;
        if (machine != kMachineNone) strikeMachine(p, v, hz, sampleRate);
    }

    /**
     * Sounds a machine: the part's variation takes its step (M6), the hit takes the part's controls
     * as varied, and the note decides the pitch (M5). Walk A's value drift, duration drift, gravity
     * and drift law are what the variation reads, so a part keeps its four source controls and they
     * mean, on a drum, how it varies.
     */
    void strikeMachine(Part &p, Voice &v, float hz, int32_t sampleRate) {
        const WalkParams &a = p.params;
        p.vary.seed(a.seed);
        p.vary.step(a.valueDrift, a.durationDrift, a.gravity, a.distribution);
        for (int i = 0; i < kMachineParams; i++) v.machineOffset[i] = p.vary.offset[i];
        p.vary.apply(p.machineParams, a.valueDrift, a.durationDrift, p.machineVaryDepth, v.machineSet);
        v.machinePitch = Voice::machinePitchFor(p, hz);
        v.releasePulls();
        v.machineTick = 0;
        v.choke = 1.0f;
        const float rate = static_cast<float>(sampleRate > 0 ? sampleRate : 48000);
        v.chokeStep = 1.0f / (0.008f * rate);
        v.machineState.select(v.machine, sampleRate);
        v.reconfigureMachine();
        v.machineState.trigger();
    }

    /**
     * The player let go of [note] on [partIndex].
     *
     * Every voice holding that note is released, not just the newest. Two voices can hold one note
     * on one part — a retrig, or two tracks addressing one channel — and leaving the older ones
     * parked would strand them sounding until something stole them.
     *
     * A note number that nothing is holding is silently nothing, which is the normal case: every
     * ONE-SHOT part in the app is sent Note Offs it has no use for.
     */
    /**
     * Cut every voice sounding on a part, as a closed hat cuts an open one: each fades over
     * [kChokeFadeSeconds] and ends. Arrives through the queue just ahead of the note that chokes,
     * so the cut and the strike land together.
     */
    void choke(uint8_t partIndex, int32_t sampleRate) {
        const uint8_t idx = static_cast<uint8_t>(partIndex & (kParts - 1));
        const float step = sampleRate > 0 ? 1.0f / (kChokeFadeSeconds * static_cast<float>(sampleRate)) : 1.0f;
        for (auto &v : voices_) {
            if (!v.active || v.part != idx) continue;
            if (v.fading) { if (v.fadeStep < step) v.fadeStep = step; continue; }
            v.fading = true;
            v.fade = 1.0f;
            v.fadeStep = step;
        }
        for (auto &t : tails_) {
            if (t.active && t.part == idx && t.fadeStep < step) t.fadeStep = step;
        }
    }

    void release(uint8_t partIndex, uint8_t note) {
        const uint8_t idx = static_cast<uint8_t>(partIndex & (kParts - 1));
        for (auto &v : voices_) {
            if (v.active && v.part == idx && v.note == note) v.noteOff();
        }
    }

    /**
     * Moves one parameter on one part.
     *
     * The value arrives normalised and is mapped here — see [exponentialRate] for why on this side
     * of the queue. Level is applied to the part directly because it is read in the mix loop and so
     * takes effect on notes already sounding; everything else goes through `adopt` or `adoptAmp`,
     * which is in force from the next strike — and, under LIVE controls, handed to the sounding
     * voices by [followPart] straight after.
     *
     * Which of the two it goes through is the one thing to get right here: a control aimed at
     * Walk B must not be written into Walk A's params, and the switch is arranged so that the A
     * cases fall out of the bottom into `adopt` while every other case returns for itself.
     */
    void applyParam(uint8_t partIndex, uint8_t param, float v) {
        if (param >= kParamCount) return;
        v = clampUnit(v);

        Part &p = parts_[partIndex & (kParts - 1)];
        if (param >= kParamMachine0 && param < kParamMachine0 + kMachineParams) {
            p.machineParams[param - kParamMachine0] = v;
            return;
        }
        WalkParams params = p.params;
        switch (param) {
            case kParamLevel:
                p.level = v;
                return;
            case kParamRate:
                if (p.freeRate) {
                    params.rateHz = exponentialRate(v, walk_limits::MIN_RATE_HZ,
                                                    walk_limits::MAX_RATE_HZ);
                    break;
                }
                // Two octaves either way about centre, which is what a rate control can usefully
                // be in PITCH mode: the note has already decided the pitch, so this detunes rather
                // than tunes. The full span belongs to FREE, where it is the horizon.
                p.rateMultiplier = exp2f((v - 0.5f) * 4.0f);
                return;
            case kParamValueDrift:
                params.valueDrift = v;
                break;
            case kParamDurationDrift:
                params.durationDrift = v;
                break;
            case kParamGravity:
                params.gravity = v;
                break;
            case kParamDistribution: {
                // Five laws over one control. Floor rather than round, so each law gets an equal
                // share of the dial, and the top of the range lands on the last one rather than
                // past it.
                const int zone = static_cast<int>(v * 5.0f);
                params.distribution = static_cast<DriftDistribution>(zone > 4 ? 4 : zone);
                break;
            }

            // Walk B and the two nonlinearities, which are a separate patch from Walk A and so
            // return rather than falling through to `adopt`.
            case kParamAmpRate: {
                WalkParams b = p.ampParams;
                // Cycles a second times breakpoints, so the control means a note length rather
                // than a traversal speed and changing `points` does not change how long a note is.
                b.rateHz = exponentialRate(v, kMinAmpCycleHz, kMaxAmpCycleHz) *
                           static_cast<float>(b.points);
                p.adoptAmp(b);
                return;
            }
            case kParamAmpValueDrift: {
                WalkParams b = p.ampParams;
                b.valueDrift = v;
                p.adoptAmp(b);
                return;
            }
            case kParamFold:
                p.fold = v;
                return;
            case kParamDecimate:
                p.decimate = v;
                return;

            // Walk C, which is a third patch again.
            case kParamModRate: {
                WalkParams c = p.modParams;
                // The whole span, unlike Walk A's rate in PITCH mode and like it in FREE: this is
                // the horizon control. Below twenty crossings a second the modulation is heard as
                // movement; above it, as timbre; and nothing in the code marks the boundary.
                c.rateHz = exponentialRate(v, walk_limits::MIN_RATE_HZ, walk_limits::MAX_RATE_HZ);
                p.adoptMod(c);
                return;
            }
            case kParamPan:
                p.pan = v * 2.0f - 1.0f;
                return;
            case kParamSend:
                p.send = v;
                return;
            case kParamEcho:
                p.echo = v;
                return;
            case kParamModDepth:
                // Bipolar about centre. The lower half of the dial inverts the modulation rather
                // than reducing it, so one control covers both directions and the centre is off.
                p.modDepth = v * 2.0f - 1.0f;
                return;

            // What the part is: reaches the next note (docs/voice-engines.md E9). Zones like the
            // drift law's, floor rather than round, so each gets an equal share of the dial.
            case kParamSource: {
                const int zone = static_cast<int>(v * static_cast<float>(kSourceCount));
                p.source = static_cast<uint8_t>(zone >= kSourceCount ? kSourceCount - 1 : zone);
                p.orbit.derive(p.source, p.params.seed);
                return;
            }
            case kParamBody: {
                const int zone = static_cast<int>(v * static_cast<float>(kBodyCount));
                p.body = static_cast<uint8_t>(zone >= kBodyCount ? kBodyCount - 1 : zone);
                return;
            }
            case kParamBodyTune:
                p.bodyTune = v;
                return;
            case kParamBodyDecay:
                p.bodyDecay = v;
                return;
            case kParamBodyDamp:
                p.bodyDamp = v;
                return;
            case kParamWavesetMode: {
                const int zone = static_cast<int>(v * kWavesetCount);
                p.wavesetMode = static_cast<uint8_t>(zone >= kWavesetCount ? kWavesetCount - 1 : zone);
                return;
            }
            case kParamWavesetAmount:
                p.wavesetAmount = v;
                return;
            case kParamWavesetMix:
                p.wavesetMix = v;
                return;
            case kParamBodyMix:
                p.bodyMix = v;
                return;
            case kParamMachine: {
                // Thirty-two zones, floor rather than round, whatever is built (M3).
                const int zone = static_cast<int>(v * static_cast<float>(kMachineZones));
                p.machine = static_cast<uint8_t>(zone >= kMachineZones ? kMachineZones - 1 : zone);
                return;
            }
            default:
                return;
        }
        p.adopt(params);
    }

    /**
     * Sets a part's drum machine and its eight controls: the fifth door (docs/drum-machines.md M2).
     * An out-of-range machine lands on none, since it comes out of a file.
     */
    void applyMachine(const EngineEvent &e) {
        Part &p = parts_[e.part & (kParts - 1)];
        p.machine = e.machine < kMachineZones ? e.machine : static_cast<uint8_t>(kMachineNone);
        const float values[kMachineParams] = {e.f0, e.f1, e.f2, e.f3, e.f4, e.f5, e.f6, e.f7};
        for (int i = 0; i < kMachineParams; i++) {
            p.machineParams[i] = std::isfinite(values[i]) ? clampUnit(values[i]) : 0.5f;
        }
    }

    /** A part's per-control variation depths; anything not a number is full depth, the default. */
    void applyMachineVary(const EngineEvent &e) {
        Part &p = parts_[e.part & (kParts - 1)];
        const float values[kMachineParams] = {e.f0, e.f1, e.f2, e.f3, e.f4, e.f5, e.f6, e.f7};
        for (int i = 0; i < kMachineParams; i++) {
            p.machineVaryDepth[i] = std::isfinite(values[i]) ? clampUnit(values[i]) : 1.0f;
        }
    }

    /**
     * Replaces a part wholesale, which is what loading a project does.
     *
     * The multiplier is cleared rather than kept: the patch is the authority on what this part is,
     * and carrying a control offset across from whatever was loaded before would leave the new
     * sound detuned by an amount nothing on screen accounts for.
     */
    void applyPatch(const EngineEvent &e) {
        Part &p = parts_[e.part & (kParts - 1)];
        WalkParams params;
        params.points = e.points;
        params.rateHz = e.f0;
        params.valueDrift = e.f1;
        params.durationDrift = e.f2;
        params.gravity = e.f3;
        params.distribution = static_cast<DriftDistribution>(e.distribution);
        params.seed = e.seed;
        p.level = e.f4;
        p.pan = clampBipolar(e.f5);
        p.send = clampUnit(e.f6);
        p.echo = clampUnit(e.f7);
        p.freeRate = e.freeRate != 0;
        p.rateMultiplier = 1.0f;
        p.adopt(params);
    }

    /**
     * Replaces the rest of a part: its contour, its envelope mode and its two nonlinearities.
     *
     * A second event rather than a wider first one, because these arrive together and mean one
     * thing — what a note on this part *becomes* after the waveform has been decided. Sent
     * alongside [applyPatch] by whatever publishes a project, and by nothing else.
     */
    void applyShape(const EngineEvent &e) {
        Part &p = parts_[e.part & (kParts - 1)];
        WalkParams b;
        b.points = e.points;
        b.rateHz = e.f0;
        b.valueDrift = e.f1;
        b.durationDrift = e.f2;
        b.gravity = e.f3;
        b.distribution = static_cast<DriftDistribution>(e.distribution);
        b.seed = e.seed;
        p.sustain = e.sustain != 0;
        p.liveControls = e.live != 0;
        p.fold = clampUnit(e.f4);
        p.decimate = clampUnit(e.f5);
        p.adoptAmp(b);
    }

    /**
     * Replaces a part's modulator: Walk C, where it points and how far it pulls.
     *
     * A third event rather than a wider second one, and the split is the design showing through —
     * three Walks, three doors. An out-of-range target lands on [kModNone] rather than on whatever
     * the switch would have fallen through to, because these values come out of a file.
     */
    void applyMod(const EngineEvent &e) {
        Part &p = parts_[e.part & (kParts - 1)];
        WalkParams c;
        c.points = e.points;
        c.rateHz = e.f0;
        c.valueDrift = e.f1;
        c.durationDrift = e.f2;
        c.gravity = e.f3;
        c.distribution = static_cast<DriftDistribution>(e.distribution);
        c.seed = e.seed;
        p.modTarget = e.modTarget < kModCount ? e.modTarget : static_cast<uint8_t>(kModNone);
        // Arrives bipolar, since it is the one control on the part that has a sign.
        p.modDepth = clampBipolar(e.f4);
        p.modStrikes = e.strikes != 0;
        p.modSource = (e.modSource >= 0 && e.modSource < kParts) ? e.modSource : static_cast<int8_t>(-1);
        p.adoptMod(c);
    }

    /**
     * Sets what a part *is*: its source, its body and the body's settings.
     *
     * A fourth door because it is a fourth meaning (docs/voice-engines.md E2): the other three say
     * what each Walk's parameters are, this says what reads them. Out-of-range values land on WALK
     * and NONE, since they come out of a file.
     */
    void applyVoice(const EngineEvent &e) {
        Part &p = parts_[e.part & (kParts - 1)];
        p.source = e.source < kSourceCount ? e.source : static_cast<uint8_t>(kSourceWalk);
        p.body = e.body < kBodyCount ? e.body : static_cast<uint8_t>(kBodyNone);
        p.bodyTune = clampUnit(e.f0);
        p.bodyDecay = clampUnit(e.f1);
        p.bodyDamp = clampUnit(e.f2);
        p.bodyMix = clampUnit(e.f3);
        p.morphSeed = e.seed;
        p.orbit.derive(p.source, p.params.seed);
        p.morph.retune(morphParamsFor(p.params, p.morphSeed));
    }

    /**
     * The one loop both mixes share: each voice into a scratch chunk, handed to [mix] with its part,
     * then the drift write-back, then the per-part followers a listening part reads.
     *
     * Chunked so the scratch is fixed-size — the callback may not allocate — and so the followers
     * move every 128 frames rather than once per callback, whatever size the device asks for.
     */
    template <typename Mix>
    void renderWith(int32_t frames, Mix mix) {
        for (int32_t at = 0; at < frames; at += kChunk) {
            const int32_t n = frames - at < kChunk ? frames - at : kChunk;
            float energy[kParts] = {};
            // Each part's voices summed, for its peak and the trace; only parts that sound are zeroed.
            bool sounding[kParts] = {};
            auto addToPart = [&](int part, const float *voice) {
                float *sum = partSum_[part];
                if (!sounding[part]) {
                    sounding[part] = true;
                    for (int32_t i = 0; i < n; i++) sum[i] = 0.0f;
                }
                for (int32_t i = 0; i < n; i++) sum[i] += voice[i];
            };
            // Tails first and without write-back: a stolen note hands nothing to its part.
            for (auto &t : tails_) {
                if (!t.active) continue;
                for (int32_t i = 0; i < n; i++) scratch_[i] = 0.0f;
                t.render(scratch_, n, parts_[t.part].level, follow_);
                mix(t.part, scratch_, at, n);
                addToPart(t.part, scratch_);
                trips_ += t.orbit.trips;
                t.orbit.trips = 0;
            }
            for (auto &v : voices_) {
                if (!v.active) continue;
                Part &p = parts_[v.part];
                for (int32_t i = 0; i < n; i++) scratch_[i] = 0.0f;
                v.render(scratch_, n, p.level, follow_);
                mix(v.part, scratch_, at, n);
                addToPart(v.part, scratch_);
                float e = 0.0f;
                for (int32_t i = 0; i < n; i++) e += scratch_[i] * scratch_[i];
                energy[v.part] += e;
                trips_ += v.orbit.trips;
                v.orbit.trips = 0;
                if (!v.active) {
                    // The whole Walk, which for a voice whose modulator was aimed at a drift bound
                    // means the part briefly inherits a *modulated* one. Harmless: `p.params` is the
                    // authority and every strike retunes from it. What is handed back is the
                    // breakpoint list and the generator behind it, not the settings.
                    p.walk = v.walk;
                    p.amp = v.amp;
                    p.mod = v.mod;
                    // A chaotic source's restart point, but only into the orbit it came from: a
                    // voice outliving a change of source or seed hands back nothing (E4).
                    if (isOrbitSource(v.source) && p.orbit.source == v.source &&
                        p.orbit.seed == v.orbit.memory.seed) {
                        p.orbit = v.orbit.handBack(v.pitched);
                    }
                    if (v.source == kSourceDust && p.orbit.source == kSourceDust &&
                        p.orbit.seed == v.walk.params().seed) {
                        p.orbit.rng = v.dust.rng;
                    }
                    if (v.source == kSourceMorph && p.morph.params().seed == v.morph.params().seed) {
                        p.morph = v.morph;
                    }
                }
            }
            for (int k = 0; k < kParts; k++) {
                if (!sounding[k]) continue;
                float peak = peaks_[k];
                for (int32_t i = 0; i < n; i++) {
                    const float a = fabsf(partSum_[k][i]);
                    if (a > peak) peak = a;
                }
                peaks_[k] = peak;
            }
            if (tracePart_ >= 0) {
                const float *sum = sounding[tracePart_] ? partSum_[tracePart_] : nullptr;
                for (int32_t i = 0; i < n; i++) {
                    trace_[traceAt_] = sum ? sum[i] : 0.0f;
                    traceAt_ = (traceAt_ + 1) % kTraceFrames;
                }
            }
            for (int k = 0; k < kParts; k++) {
                // RMS, doubled so a full-scale Walk (RMS about a half) reads near one.
                float level = 2.0f * sqrtf(energy[k] / static_cast<float>(n));
                if (level > 1.0f) level = 1.0f;
                const float coef = level > follow_[k] ? kFollowAttack : kFollowRelease;
                follow_[k] += (level - follow_[k]) * coef;
            }
        }
    }

    float scratch_[kChunk] = {};
    float follow_[kParts] = {};
    /** Callback-only, like the voices summed into them. See [peaks] and [setTracePart]. */
    float partSum_[kParts][kChunk] = {};
    float peaks_[kParts] = {};
    int tracePart_ = -1;
    float trace_[kTraceFrames] = {};
    int traceAt_ = 0;

    Voice voices_[kMaxVoices];
    Voice tails_[kTails];
    Part parts_[kParts];

    /** Callback-only, like the voices it orders. */
    uint32_t serial_ = 0;

    /** Divergence restarts across every chaotic voice. See [guardTrips]. */
    uint32_t trips_ = 0;

public:
    /**
     * How many times a chaotic source has diverged and been restarted from its origin (E5), since
     * the pool was made. A reading, not an alarm: Hénon diverges across much of its parameter plane
     * and the mod bus will take it there. What the guard prevents is a NaN, which is silence.
     */
    uint32_t guardTrips() const { return trips_; }
};

/**
 * Where inside a burst each event lands.
 *
 * Events used to be applied at the start of whichever callback drained them, so two notes posted a
 * millisecond apart either landed together or a whole burst apart — up to 2 ms of error on every
 * note, on top of whatever the sequencer's own threads add. For a glitch sequencer whose retrigs
 * run at 1/32 × 8 that is audible as smear.
 *
 * Now every event carries the time it was posted, and the callback places it [delayNs] later at the
 * matching frame. With the delay equal to one burst, an event posted at any moment during the
 * previous burst lands inside this one at the offset it was posted at, so the spacing between
 * events is kept to the sample and only a constant 2 ms is added. Order is never changed: offsets
 * are forced non-decreasing in posting order, and once one event is deferred to a later burst so
 * is everything posted after it.
 *
 * Callback-owned, like the pool. Fixed capacity, because the callback may not allocate; an event
 * that finds it full is dropped and counted, exactly as a full queue always did.
 */
constexpr int kTimelineSlots = 512;

class Timeline {
public:
    /** Appends in posting order. False when full. */
    bool add(const EngineEvent &e) {
        if (count_ >= kTimelineSlots) return false;
        // Assigning a trivially copyable member is what begins its life in the union.
        events_[count_++].event = e;
        return true;
    }

    /** Panic's half: notes and note offs waiting here go, parameters and patches stay. */
    void dropNotes() {
        int kept = 0;
        for (int i = 0; i < count_; i++) {
            const uint8_t k = events_[i].event.kind;
            if (k == kEventNote || k == kEventNoteOff) continue;
            events_[kept++].event = events_[i].event;
        }
        count_ = kept;
    }

    int pending() const { return count_; }

    /** Forgets everything waiting. Only while no callback can be running: open and close. */
    void clear() { count_ = 0; }

    /**
     * Renders [frames] into [out], applying each due event at its frame.
     *
     * [nowNs] is when this burst is being computed, on the same clock the events were stamped with.
     * An event whose place falls past the end of the burst waits for the next one. An unstamped
     * event, or one whose place is absurdly far away either side — a clock the stamp did not come
     * from — is applied at once rather than trusted.
     */
    void render(VoicePool &pool, float *out, int32_t frames, int64_t nowNs, int32_t sampleRate,
                int64_t delayNs) {
        renderWith(pool, frames, nowNs, sampleRate, delayNs,
                   [&](int32_t at, int32_t n) { pool.render(out + at, n); });
    }

    /** [render], mixing to stereo and the send bus. */
    void renderStereo(VoicePool &pool, float *left, float *right, float *send, int32_t frames,
                      int64_t nowNs, int32_t sampleRate, int64_t delayNs) {
        renderWith(pool, frames, nowNs, sampleRate, delayNs, [&](int32_t at, int32_t n) {
            pool.renderStereo(left + at, right + at, send + at, n);
        });
    }

    /** The same, and the echo's two sides. */
    void renderStereo(VoicePool &pool, float *left, float *right, float *send, float *echoL, float *echoR,
                      int32_t frames, int64_t nowNs, int32_t sampleRate, int64_t delayNs) {
        renderWith(pool, frames, nowNs, sampleRate, delayNs, [&](int32_t at, int32_t n) {
            pool.renderStereo(left + at, right + at, send + at, echoL + at, echoR + at, n);
        });
    }

    /** Both of the above: [segment] renders frames [at, at + n) between events. */
    template <typename Segment>
    void renderWith(VoicePool &pool, int32_t frames, int64_t nowNs, int32_t sampleRate,
                    int64_t delayNs, Segment segment) {
        int32_t cursor = 0;
        int applied = 0;
        const double framesPerNs = static_cast<double>(sampleRate) / 1e9;
        const int64_t horizon = static_cast<int64_t>(frames) * 8;
        for (; applied < count_; applied++) {
            const EngineEvent &e = events_[applied].event;
            int64_t at = 0;
            if (e.atNs != 0) {
                at = static_cast<int64_t>(
                    std::floor(static_cast<double>(e.atNs + delayNs - nowNs) * framesPerNs));
                if (at > horizon) at = 0;
            }
            if (at < cursor) at = cursor;
            if (at >= frames) break;
            if (at > cursor) {
                segment(cursor, static_cast<int32_t>(at) - cursor);
                cursor = static_cast<int32_t>(at);
            }
            pool.handle(e, sampleRate);
        }
        if (cursor < frames) segment(cursor, frames - cursor);
        // Shift what is left to the front. Rarely more than a handful.
        const int left = count_ - applied;
        for (int i = 0; i < left; i++) events_[i].event = events_[applied + i].event;
        count_ = left;
    }

private:
    /**
     * One slot of the timeline. A union, so a slot has no default contents: [EngineEvent]'s
     * defaults are not all zero (`modSource` is -1, `live` is 1), and an array of them gave the
     * engine's global Timeline a non-zero image, which put 36 KB of it into .data and so into the
     * library. Every slot is written by [add] before anything reads it.
     */
    union Slot {
        EngineEvent event;
        Slot() {}
    };

    Slot events_[kTimelineSlots];
    int count_ = 0;
};

/**
 * What happens to the sum of the voices on its way to the speaker.
 *
 * Three things, in order, and each one is here because the Walk is not a sine:
 *
 *  - **A DC blocker.** A Walk's breakpoints are drawn at random and do not average to zero, and the
 *    wavefolder moves the average further. So every voice carries an offset, shaped by its contour —
 *    a thump per note and a sum that leans to one side of the soft clip, costing headroom and
 *    distorting asymmetrically. A one-pole high-pass at 10 Hz removes it without touching anything
 *    a listener would call bass.
 *  - **Output gain, then the saturator.** `x / (1 + |x|)` has unit slope at zero and never passes
 *    one, so the gain in front of it is a level at the quiet end and a drive at the loud end. The
 *    old fixed 0.25 put one full-scale voice at about -15 dBFS; [kDefaultOutputDb] is 6 dB above
 *    that, and the control spans [kMinOutputDb, kMaxOutputDb] around the same reference.
 *  - **A peak**, per burst, for a meter. Measured after the saturator, so it is what was played.
 */
constexpr float kOutputReference = 0.25f;
constexpr float kDefaultOutputDb = 6.0f;
constexpr float kMinOutputDb = -24.0f;
constexpr float kMaxOutputDb = 18.0f;
constexpr float kDcBlockHz = 10.0f;

struct MixBus {
    float gain = kOutputReference;
    float pole = 0.9987f;
    float x1 = 0.0f;
    float y1 = 0.0f;

    MixBus() { setOutputDb(kDefaultOutputDb); }

    void prepare(int32_t sampleRate) {
        pole = sampleRate > 0
                   ? 1.0f - 2.0f * static_cast<float>(walk_limits::PI) * kDcBlockHz /
                                static_cast<float>(sampleRate)
                   : 0.9987f;
        x1 = 0.0f;
        y1 = 0.0f;
        x1r = 0.0f;
        y1r = 0.0f;
    }

    void setOutputDb(float db) {
        if (!(db == db)) db = kDefaultOutputDb;
        if (db < kMinOutputDb) db = kMinOutputDb;
        if (db > kMaxOutputDb) db = kMaxOutputDb;
        gain = kOutputReference * powf(10.0f, db / 20.0f);
    }

    float x1r = 0.0f;
    float y1r = 0.0f;

    /** [process] for two channels, each with its own DC state. Returns the louder peak. */
    float processStereo(float *left, float *right, int32_t frames) {
        float peak = 0.0f;
        for (int32_t i = 0; i < frames; i++) {
            float yl = left[i] - x1 + pole * y1;
            float yr = right[i] - x1r + pole * y1r;
            if (fabsf(yl) < 1e-20f) yl = 0.0f;
            if (fabsf(yr) < 1e-20f) yr = 0.0f;
            x1 = left[i];
            y1 = yl;
            x1r = right[i];
            y1r = yr;
            const float sl = yl * gain;
            const float sr = yr * gain;
            left[i] = sl / (1.0f + fabsf(sl));
            right[i] = sr / (1.0f + fabsf(sr));
            const float a = fabsf(left[i]) > fabsf(right[i]) ? fabsf(left[i]) : fabsf(right[i]);
            if (a > peak) peak = a;
        }
        return peak;
    }

    /** Filters, gains and saturates [out] in place. Returns the burst's peak. */
    float process(float *out, int32_t frames) {
        float peak = 0.0f;
        for (int32_t i = 0; i < frames; i++) {
            const float x = out[i];
            float y = x - x1 + pole * y1;
            // Below any audible level, and a denormal on the next sample if left alone.
            if (fabsf(y) < 1e-20f) y = 0.0f;
            x1 = x;
            y1 = y;
            const float s = y * gain;
            const float o = s / (1.0f + fabsf(s));
            out[i] = o;
            const float a = fabsf(o);
            if (a > peak) peak = a;
        }
        return peak;
    }
};

} // namespace kollatz

#endif // KOLLATZ_PARTS_H
