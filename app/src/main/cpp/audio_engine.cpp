// The instrument's own voice.
//
// A stream that opens on demand, sixteen voices that can be struck, and silence that costs
// nothing. What a voice *sounds* like lives in walk.h: a read head crossing a drifting list
// of breakpoints, whose straight segments between them are the waveform. Notes still arrive
// through the sequencer's existing sink, so no sequencing logic has to know this file exists.
//
// Phases 1 to 4 of docs/synth-voice.md, which is worth reading before changing anything here.
//
// **Whether a control reaches the note already sounding is the part's choice** (`Part::liveControls`).
// PER NOTE is D5's copy-at-strike, which keeps a per-step lock from rewriting the step before it;
// LIVE, the default, hands every control to the sounding voices of the part except the four that
// would restructure them. Level reaches a sounding note either way.
//
// Three rules govern everything below, and they are what make an audio callback different
// from ordinary code:
//
//   1. The callback never allocates, never locks and never blocks. Its deadline is about
//      two milliseconds on the device this was measured on, and missing it is an audible
//      click rather than a slow frame.
//   2. Nothing is shared with the sequencer except one lock-free queue. A note arrives as
//      an entry the callback drains, not as a handshake — and every field of every voice
//      belongs to the callback alone, which is what makes that true rather than nearly
//      true.
//   3. Silence is free. With nothing routed inward the stream is not open at all — someone
//      sequencing only hardware pays nothing for an engine they are not using, which is a
//      constraint on the whole design rather than an optimisation.
//
// AAudio directly rather than Oboe, and that was measured rather than assumed. Oboe wraps
// this same API; its prefab package is built against the shared STL, so taking it meant
// shipping libc++_shared.so too — 1558 KB per user against 15 KB for this, four fifths of
// it the STL rather than Oboe. What Oboe would have supplied and this file therefore has
// to supply itself is disconnect handling, which is [errorCallback] below.

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <atomic>
#include <cmath>
#include <pthread.h>
#include <time.h>
#include <unistd.h>

#include "parts.h"

#define TAG "KollatzAudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

using kollatz::EngineEvent;
using kollatz::kEventNote;
using kollatz::kEventNoteOff;
using kollatz::kEventChoke;
using kollatz::kEventParam;
using kollatz::kEventPatch;
using kollatz::kEventMod;
using kollatz::kEventShape;
using kollatz::kEventVoice;
using kollatz::kParts;

// The normal sequencer never approaches this queue's capacity, but the device contention probe
// deliberately posts 200 parameter moves and 200 notes without yielding. The queue has to absorb
// that whole producer burst; otherwise the probe measures its own undersized harness rather than
// callback contention. 512 flat EngineEvents cost about 24 KiB and leave room for events racing
// the probe from the sequencer while preserving a power-of-two ring.
constexpr uint32_t kEventSlots = 512;
constexpr uint32_t kEventMask = kEventSlots - 1;


/**
 * The one thing the sequencer and the callback share.
 *
 * It replaces the control thread reaching into a [Voice] directly, which was correct only
 * while a voice was free. Under a full engine the same call *stole* a sounding voice —
 * writing phase, amplitude and increment into a struct the callback was reading and, at
 * the end of [Voice::render], writing back. The stolen note was born and then immediately
 * overwritten by the decayed amplitude of the note it replaced, so it arrived silent or
 * not at all. Sixteen simultaneous voices is a normal amount for this instrument, so this
 * was not a corner.
 *
 * Dmitry Vyukov's bounded MPMC ring, single-consumer here. A per-slot generation number is
 * what makes it lock-free without a lock and without a spin: a producer can tell an empty
 * slot from one another producer has claimed from one the callback has not yet drained,
 * reading only the slot. Multiple producers matter — `MidiController` feeds this from
 * whichever coroutine played the note, deliberately, so notes are not delayed behind the
 * hardware sender's pacing.
 */
struct EventQueue {

    struct Slot {
        std::atomic<uint32_t> seq{0};
        EngineEvent event;
    };

    Slot slots[kEventSlots];
    std::atomic<uint32_t> enqueuePos{0};
    std::atomic<uint32_t> dequeuePos{0};

    EventQueue() {
        for (uint32_t i = 0; i < kEventSlots; i++) {
            slots[i].seq.store(i, std::memory_order_relaxed);
        }
    }

    /** Posts an entry. False when the queue is full, which drops it rather than blocking. */
    bool push(const EngineEvent &event) {
        uint32_t pos = enqueuePos.load(std::memory_order_relaxed);
        Slot *slot;
        for (;;) {
            slot = &slots[pos & kEventMask];
            const uint32_t seq = slot->seq.load(std::memory_order_acquire);
            const int32_t diff = static_cast<int32_t>(seq) - static_cast<int32_t>(pos);
            if (diff == 0) {
                if (enqueuePos.compare_exchange_weak(
                        pos, pos + 1, std::memory_order_relaxed)) {
                    break;
                }
            } else if (diff < 0) {
                return false;
            } else {
                pos = enqueuePos.load(std::memory_order_relaxed);
            }
        }
        slot->event = event;
        slot->seq.store(pos + 1, std::memory_order_release);
        return true;
    }

    /** Takes the oldest entry. Callback only, and never blocks. */
    bool pop(EngineEvent &out) {
        const uint32_t pos = dequeuePos.load(std::memory_order_relaxed);
        Slot *slot = &slots[pos & kEventMask];
        const uint32_t seq = slot->seq.load(std::memory_order_acquire);
        if (static_cast<int32_t>(seq) - static_cast<int32_t>(pos + 1) != 0) return false;
        out = slot->event;
        dequeuePos.store(pos + 1, std::memory_order_relaxed);
        slot->seq.store(pos + kEventSlots, std::memory_order_release);
        return true;
    }
};

/**
 * The parts, the voices, and every rule connecting them. See parts.h.
 *
 * Callback-owned in its entirety, which is what the queue below exists to make true. A control
 * thread reaching into this directly is the bug that made a stolen voice arrive silent.
 */
kollatz::VoicePool g_pool;

EventQueue g_events;
std::atomic<int32_t> g_sampleRate{0};
std::atomic<bool> g_silence{false};
std::atomic<uint32_t> g_dropped{0};

/** Events drained from the queue and waiting for their frame. Callback-owned. See parts.h. */
kollatz::Timeline g_timeline;
/** One burst, in nanoseconds: how far behind its posting time an event is placed. */
std::atomic<int64_t> g_delayNs{2000000};

/** CLOCK_MONOTONIC, which is what System.nanoTime reads on Android. */
int64_t monotonicNs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

/** Stamps and posts. Every JNI entry that queues an event comes through here. */
bool post(EngineEvent &e) {
    e.atNs = monotonicNs();
    return g_events.push(e);
}

/**
 * The part the UI is looking at, or -1. When set, the callback writes that part's three Walks
 * (VoicePool::snapshot) about thirty times a second into [g_snapshot] under a seqlock: [g_snapshotSeq]
 * is odd while a write is in progress, and a reader that sees it change retries. Atomics rather than
 * a plain buffer so that a torn read is a retry rather than undefined behaviour.
 *
 * Nothing is written while nobody is watching, so the picture costs a hardware-only rig nothing and a
 * rig with the SND screen closed nothing either.
 */
std::atomic<int32_t> g_watchPart{-1};
std::atomic<uint32_t> g_snapshotSeq{0};
std::atomic<float> g_snapshot[kollatz::kSnapshotFloats];
float g_snapshotScratch[kollatz::kSnapshotFloats];
int32_t g_framesSinceSnapshot = 0;

/**
 * The watched part's last [kollatz::kTraceFrames] output samples, published with its picture and
 * under the same kind of seqlock, so the sound display can draw what the part played behind the
 * shape that made it. Its own lock rather than more floats on the picture's, so the picture's
 * layout (mirrored in `WalkSnapshot.kt`) does not move.
 */
std::atomic<uint32_t> g_traceSeq{0};
std::atomic<float> g_trace[kollatz::kTraceFrames];
float g_traceScratch[kollatz::kTraceFrames];

/**
 * Each part's loudest sample since the UI last read it, for the mix meters. The callback raises
 * them after every burst; the reader clears them, as with [g_peak].
 */
std::atomic<float> g_partPeaks[kParts];

/** Frames per inner pass of the callback; the scratch below is this long. */
constexpr int32_t kCallbackChunk = 512;
float g_left[kCallbackChunk];
float g_right[kCallbackChunk];
float g_send[kCallbackChunk];
float g_echoL[kCallbackChunk];
float g_echoR[kCallbackChunk];

/** Channels the stream was actually opened with. Two asked for; a device may give one. */
std::atomic<int32_t> g_channels{2};

/**
 * The space and the echo, callback-owned once the stream starts (fx.h). Their settings arrive
 * through [g_fx], one atomic per [kollatz::FxParam], stored rather than queued because only the
 * latest value of a setting matters. [g_fxAsked] has a bit for each setting the UI has ever sent;
 * one it has not keeps the effect's own default. Zero-initialised, all of it, so none of it is
 * shipped in .data.
 */
kollatz::Space g_space;
kollatz::Echo g_echo;
std::atomic<float> g_fx[kollatz::kFxCount];
std::atomic<uint32_t> g_fxAsked{0};
static_assert(kollatz::kFxCount <= 32, "one bit per setting in g_fxAsked");
/** What the callback last handed each effect, and which it has handed at all since the stream opened. */
float g_fxApplied[kollatz::kFxCount];
uint32_t g_fxAppliedMask = 0;

/** Callback only: adopts whatever the UI last asked of either effect, when it has moved. */
void applyFxSettings() {
    const uint32_t asked = g_fxAsked.load(std::memory_order_acquire);
    if (asked == 0) return;
    for (int id = 0; id < kollatz::kFxCount; id++) {
        const uint32_t bit = 1u << id;
        if ((asked & bit) == 0) continue;
        const float v = g_fx[id].load(std::memory_order_relaxed);
        if ((g_fxAppliedMask & bit) != 0 && v == g_fxApplied[id]) continue;
        g_fxApplied[id] = v;
        g_fxAppliedMask |= bit;
        kollatz::applyFx(g_space, g_echo, id, v);
    }
}

/** Sum -> DC blocker -> output gain -> saturator. Callback-owned once the stream starts. */
kollatz::MixBus g_bus;
/** The output level the UI asked for, in dB. Read by the callback, which applies it when it moves. */
std::atomic<float> g_outputDb{kollatz::kDefaultOutputDb};
float g_busDb = kollatz::kDefaultOutputDb;
/** The loudest sample since the meter last read it. The callback raises it; the reader clears it. */
std::atomic<float> g_peak{0.0f};

/**
 * The pool's divergence-restart count (docs/voice-engines.md E5), copied out by the callback after
 * each burst so another thread can read it without touching the pool.
 */
std::atomic<uint32_t> g_guardTrips{0};

// Guards the stream pointer between start, stop and the reconnect thread. Never taken by
// the data callback, which touches only the voices.
//
// pthreads rather than <mutex> and <thread>, and the reason is size rather than taste:
// those two headers pull enough of the static libc++ runtime behind them to take this
// library from about 30 KB to 423 KB, which is most of what dropping Oboe saved. The
// platform primitives underneath are what they wrap anyway.
pthread_mutex_t g_streamLock = PTHREAD_MUTEX_INITIALIZER;
AAudioStream *g_stream = nullptr;

/**
 * Asks the system for the clock the callback needs (Android 13+, the performance hint API).
 *
 * Measured on a Pixel 6a: left to the scheduler, the callback's little core sat at 300-930 MHz,
 * where a 96-frame callback took 1 ms on average and 2.4 ms at worst, past its deadline, about
 * eight underruns a second. The same callback takes 0.07-0.2 ms once the clock rises. A hint
 * session tells the system how long the callback should take and how long it did, and the
 * system raises the clock until the two meet.
 *
 * Looked up rather than linked, because the API arrived in 33 and minSdk is 26. The session is
 * opened off the callback, by [hintThread], because opening it is a binder call, and the callback
 * never blocks (rule 1). Reporting a duration is not a wait: the platform batches reports and sends
 * them one-way. It may take a lock of its own for that bookkeeping, which bends rule 1 knowingly:
 * Oboe makes the same call from its callbacks, and what it buys is measured above.
 * docs/audio-underruns-2026-12-05.md has the measurements and how to repeat them.
 */
struct HintApi {
    void *(*getManager)() = nullptr;
    void *(*createSession)(void *, const int32_t *, size_t, int64_t) = nullptr;
    int (*report)(void *, int64_t) = nullptr;
    void (*close)(void *) = nullptr;

    bool load() {
        if (report != nullptr) return true;
        // Below 33 the symbols are not there and this returns false, which is all the check needed.
        void *lib = dlopen("libandroid.so", RTLD_NOW | RTLD_NOLOAD);
        if (lib == nullptr) lib = dlopen("libandroid.so", RTLD_NOW);
        if (lib == nullptr) return false;
        getManager = reinterpret_cast<void *(*)()>(dlsym(lib, "APerformanceHint_getManager"));
        createSession = reinterpret_cast<void *(*)(void *, const int32_t *, size_t, int64_t)>(
                dlsym(lib, "APerformanceHint_createSession"));
        close = reinterpret_cast<void (*)(void *)>(dlsym(lib, "APerformanceHint_closeSession"));
        auto r = reinterpret_cast<int (*)(void *, int64_t)>(dlsym(lib, "APerformanceHint_reportActualWorkDuration"));
        if (getManager == nullptr || createSession == nullptr || close == nullptr || r == nullptr) return false;
        report = r;
        return true;
    }
};
HintApi g_hintApi;  // Loaded under [g_streamLock].

/** The callback's thread and its first burst's length, published by its first call on a stream. */
std::atomic<int32_t> g_callbackTid{0};
std::atomic<int32_t> g_callbackFrames{0};
/** The open session, or null. Set by [hintThread]; read by the callback; closed with the stream. */
std::atomic<void *> g_hintSession{nullptr};
/** The burst length the session's target was set for: reports are scaled to it. */
std::atomic<int32_t> g_hintFrames{0};
/** Counts opens, so a hint thread that outlives its stream does not attach to the next one. */
std::atomic<uint32_t> g_streamGeneration{0};

/**
 * Half the burst: the target the system is asked to hold the callback to. Half rather than all
 * of it, because a callback that takes exactly its burst has nothing left for the note that lands
 * on a heavy one.
 */
constexpr int64_t kHintTargetFraction = 2;

/**
 * The buffer the stream plays from, callback-owned once it starts. It opens at two bursts, the
 * lowest latency that is safe, and grows by a burst each time AAudio counts an underrun, up to
 * [g_bufferCap]: a phone that cannot hold two bursts gets the few milliseconds it needs instead
 * of a click every time it falls behind. It does not shrink; a reopen starts again from two.
 */
int32_t g_burstFrames = 0;
int32_t g_bufferFrames = 0;
int32_t g_bufferCap = 0;
int32_t g_xruns = 0;
/** The most the buffer grows to, in milliseconds. A phone's shared path is usually 20 or more. */
constexpr int32_t kMaxBufferMs = 12;

// Whether the app wants audio at all, as distinct from whether a stream happens to be
// open. Guarded by [g_streamLock] like the pointer it qualifies.
//
// The two differ exactly when a reconnect is in flight, and that is the whole reason this
// exists: a disconnect leaves a detached thread on its way to reopen, and if the user
// stops the engine before it arrives, reopening would hand them a stream they had just
// closed. Silence is a promise this file makes, so it needs somewhere to record that
// silence was asked for.
bool g_shouldRun = false;

/** A scoped lock, since std::lock_guard came from the header being avoided. */
struct Guard {
    explicit Guard(pthread_mutex_t &m) : m_(m) { pthread_mutex_lock(&m_); }
    ~Guard() { pthread_mutex_unlock(&m_); }
    Guard(const Guard &) = delete;
    Guard &operator=(const Guard &) = delete;
private:
    pthread_mutex_t &m_;
};

static_assert((kEventSlots & kEventMask) == 0, "ring indexing assumes a power of two");

aaudio_data_callback_result_t dataCallback(
        AAudioStream *stream, void * /*userData*/, void *audioData, int32_t numFrames) {
    const int64_t began = monotonicNs();
    auto *out = static_cast<float *>(audioData);
    const int32_t channels = g_channels.load(std::memory_order_relaxed);

    // Who this thread is, for [hintThread], which cannot know until the stream has started.
    if (g_callbackTid.load(std::memory_order_relaxed) == 0) {
        g_callbackFrames.store(numFrames, std::memory_order_relaxed);
        g_callbackTid.store(gettid(), std::memory_order_release);
    }

    // An underrun since the last call: give the buffer another burst, while under the cap.
    // AAudio lists its getters as safe in a callback. The setter is not on that list, but it moves
    // a threshold in this process and no further, and Oboe's latency tuner calls it from the
    // callback for the same purpose.
    const int32_t xruns = AAudioStream_getXRunCount(stream);
    if (xruns > g_xruns) {
        g_xruns = xruns;
        if (g_bufferFrames < g_bufferCap) {
            const int32_t want = g_bufferFrames + g_burstFrames < g_bufferCap
                    ? g_bufferFrames + g_burstFrames : g_bufferCap;
            const int32_t got = AAudioStream_setBufferSizeInFrames(stream, want);
            // What the stream took, which may be less than asked; refused, stop asking.
            g_bufferFrames = got > g_bufferFrames ? got : g_bufferCap;
        }
    }

    // Panic is consumed before the queue is drained, and takes the notes in it with it. One that
    // raced it into the same burst is discarded alongside the voices; the alternative is a panic
    // that leaves something ringing, and two milliseconds is not a window a player can aim at.
    //
    // Parameters and patches survive it, and that asymmetry is deliberate. Panic means stop
    // sounding, not forget what you are — dropping a patch here would leave the engine holding
    // settings the project no longer contains, with nothing to trigger a republish.
    const bool silenced = g_silence.exchange(false, std::memory_order_acquire);
    if (silenced) {
        g_pool.silence();
        g_timeline.dropNotes();
    }

    const int32_t rate = g_sampleRate.load(std::memory_order_relaxed);
    EngineEvent e;
    while (g_events.pop(e)) {
        // A note that raced the panic into this burst is dropped, and so is the note off that
        // would have ended it — there is nothing left for either to reach. A parameter or a patch
        // is not. Whether the entry is still wanted is a question about the stream, so it is
        // answered here rather than inside the pool.
        if (silenced && (e.kind == kEventNote || e.kind == kEventNoteOff)) continue;
        if (!g_timeline.add(e)) g_dropped.fetch_add(1, std::memory_order_relaxed);
    }

    // DC blocker, output gain, then a saturator rather than a hard ceiling (D10). See MixBus in
    // parts.h for why each of the three is there.
    const float db = g_outputDb.load(std::memory_order_relaxed);
    if (db != g_busDb) {
        g_busDb = db;
        g_bus.setOutputDb(db);
    }
    applyFxSettings();

    // In chunks, because the scratch has to be fixed-size and a device may ask for any number of
    // frames. Each chunk: events at their frames (Timeline), the voices panned into the field and
    // the two send buses, the echo returned into both sides and into the space's bus, the space
    // returned into both sides, then the bus, then interleave.
    const int64_t now = monotonicNs();
    const int64_t delay = g_delayNs.load(std::memory_order_relaxed);
    float peak = 0.0f;
    for (int32_t at = 0; at < numFrames; at += kCallbackChunk) {
        const int32_t n = numFrames - at < kCallbackChunk ? numFrames - at : kCallbackChunk;
        for (int32_t i = 0; i < n; i++) {
            g_left[i] = 0.0f;
            g_right[i] = 0.0f;
            g_send[i] = 0.0f;
            g_echoL[i] = 0.0f;
            g_echoR[i] = 0.0f;
        }
        const int64_t chunkNs = rate > 0 ? now + static_cast<int64_t>(at) * 1000000000LL / rate : now;
        g_timeline.renderStereo(g_pool, g_left, g_right, g_send, g_echoL, g_echoR, n, chunkNs, rate, delay);
        g_echo.process(g_echoL, g_echoR, g_left, g_right, g_send, n);
        g_space.process(g_send, g_left, g_right, n);
        const float p = g_bus.processStereo(g_left, g_right, n);
        if (p > peak) peak = p;
        if (channels >= 2) {
            for (int32_t i = 0; i < n; i++) {
                out[(at + i) * channels] = g_left[i];
                out[(at + i) * channels + 1] = g_right[i];
                for (int32_t c = 2; c < channels; c++) out[(at + i) * channels + c] = 0.0f;
            }
        } else {
            // A device that would only give one channel hears the sum of the field.
            for (int32_t i = 0; i < n; i++) out[at + i] = 0.5f * (g_left[i] + g_right[i]);
        }
    }

    const float *partPeaks = g_pool.peaks();
    for (int k = 0; k < kParts; k++) {
        if (partPeaks[k] > g_partPeaks[k].load(std::memory_order_relaxed)) {
            g_partPeaks[k].store(partPeaks[k], std::memory_order_relaxed);
        }
    }
    g_pool.clearPeaks();

    const int32_t watched = g_watchPart.load(std::memory_order_relaxed);
    // Takes effect from the next burst; the trace of the part being left is dropped, not shown.
    g_pool.setTracePart(watched);
    g_framesSinceSnapshot += numFrames;
    if (watched >= 0 && rate > 0 && g_framesSinceSnapshot >= rate / 30) {
        g_framesSinceSnapshot = 0;
        g_pool.snapshot(static_cast<uint8_t>(watched), g_snapshotScratch);
        const uint32_t seq = g_snapshotSeq.load(std::memory_order_relaxed);
        g_snapshotSeq.store(seq + 1, std::memory_order_relaxed);
        std::atomic_thread_fence(std::memory_order_release);
        for (int i = 0; i < kollatz::kSnapshotFloats; i++) {
            g_snapshot[i].store(g_snapshotScratch[i], std::memory_order_relaxed);
        }
        g_snapshotSeq.store(seq + 2, std::memory_order_release);

        g_pool.copyTrace(g_traceScratch);
        const uint32_t traceSeq = g_traceSeq.load(std::memory_order_relaxed);
        g_traceSeq.store(traceSeq + 1, std::memory_order_relaxed);
        std::atomic_thread_fence(std::memory_order_release);
        for (int i = 0; i < kollatz::kTraceFrames; i++) {
            g_trace[i].store(g_traceScratch[i], std::memory_order_relaxed);
        }
        g_traceSeq.store(traceSeq + 2, std::memory_order_release);
    }
    g_guardTrips.store(g_pool.guardTrips(), std::memory_order_relaxed);
    if (peak > g_peak.load(std::memory_order_relaxed)) {
        g_peak.store(peak, std::memory_order_relaxed);
    }

    // How long this took, scaled to the burst the target was set for, so a call that was handed
    // more or fewer frames than the first still reads against the same target.
    void *session = g_hintSession.load(std::memory_order_acquire);
    if (session != nullptr && numFrames > 0) {
        const int64_t took = monotonicNs() - began;
        const int32_t frames = g_hintFrames.load(std::memory_order_relaxed);
        const int64_t scaled = frames > 0 ? took * frames / numFrames : took;
        if (scaled > 0) g_hintApi.report(session, scaled);
    }
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

bool openLocked();

/**
 * Stops and closes the stream, then the hint session that was timing it. Caller holds
 * [g_streamLock]. The session goes after the stream, so no callback can be reporting to it.
 */
void closeLocked() {
    if (g_stream == nullptr) return;
    // Rate first: it is the gate on [EventQueue::push], so clearing it stops producers
    // before the stream they were feeding goes away.
    g_sampleRate.store(0);
    AAudioStream_requestStop(g_stream);
    LOGI("closing: %d underruns, buffer %d frames, hint %s",
         AAudioStream_getXRunCount(g_stream), AAudioStream_getBufferSizeInFrames(g_stream),
         g_hintSession.load() != nullptr ? "on" : "off");
    AAudioStream_close(g_stream);
    g_stream = nullptr;
    void *session = g_hintSession.exchange(nullptr);
    if (session != nullptr) g_hintApi.close(session);
}

/**
 * Opens the hint session for the stream of [generation], once its callback has said which thread
 * it runs on. Detached, like the reconnect thread, and for the same reason: what it waits on
 * belongs to the stream, which may be gone by the time it is ready, so it checks before acting.
 */
void *hintThread(void *arg) {
    const auto generation = static_cast<uint32_t>(reinterpret_cast<uintptr_t>(arg));
    int32_t tid = 0;
    // The first callback comes within a few bursts of start; two seconds is a stream that never ran.
    for (int i = 0; i < 200 && tid == 0; i++) {
        timespec pause{0, 10000000};
        nanosleep(&pause, nullptr);
        if (g_streamGeneration.load() != generation) return nullptr;
        tid = g_callbackTid.load(std::memory_order_acquire);
    }
    if (tid == 0) return nullptr;
    Guard guard(g_streamLock);
    if (g_stream == nullptr || g_streamGeneration.load() != generation || g_hintSession.load() != nullptr) {
        return nullptr;
    }
    const int32_t rate = g_sampleRate.load();
    const int32_t frames = g_callbackFrames.load();
    if (rate <= 0 || frames <= 0 || !g_hintApi.load()) {
        LOGI("no performance hint on this device");
        return nullptr;
    }
    void *manager = g_hintApi.getManager();
    const int64_t target = static_cast<int64_t>(frames) * 1000000000LL / rate / kHintTargetFraction;
    void *session = manager != nullptr ? g_hintApi.createSession(manager, &tid, 1, target) : nullptr;
    if (session == nullptr) {
        LOGW("performance hint refused");
        return nullptr;
    }
    g_hintFrames.store(frames, std::memory_order_relaxed);
    g_hintSession.store(session, std::memory_order_release);
    LOGI("performance hint on: thread %d, target %lld us for %d frames",
         tid, static_cast<long long>(target / 1000), frames);
    return nullptr;
}

/**
 * A disconnect is routine rather than exceptional: headphones come out mid-set, or the
 * device switches route, and the stream dies under us.
 *
 * AAudio forbids closing the stream from inside this callback, so the work is handed to a
 * detached thread. This is the one thing Oboe would have done for us, and it is why
 * dropping Oboe is a trade rather than a free win.
 */
void errorCallback(AAudioStream * /*stream*/, void * /*userData*/, aaudio_result_t error) {
    LOGW("stream error: %s", AAudio_convertResultToText(error));
    if (error != AAUDIO_ERROR_DISCONNECTED) return;

    pthread_t reconnect;
    if (pthread_create(&reconnect, nullptr, [](void *) -> void * {
            Guard guard(g_streamLock);
            closeLocked();
            // Voices are dropped rather than carried across: their phase increments belong
            // to the old stream's sample rate, and the new route may not share it.
            // [openLocked] does the dropping, and can touch them because the stream it is
            // reopening is closed at this point.
            if (!g_shouldRun) {
                LOGI("not reopening: stopped while disconnected");
            } else if (openLocked()) {
                LOGI("reopened after disconnect");
            } else {
                LOGW("reopen after disconnect failed");
            }
            return nullptr;
        }, nullptr) == 0) {
        pthread_detach(reconnect);
    } else {
        LOGW("could not start reconnect thread");
    }
}

/**
 * Opens and starts the stream. Caller holds [g_streamLock].
 *
 * The queue and the voices are cleared here rather than on stop. Both are safe to touch at
 * this point for the same reason: the stream is closed, so the callback — the only other
 * party to either — cannot be running. Notes posted while the engine was shut are stale by
 * definition, and the alternative is a burst of them the instant it opens.
 */
bool openLocked() {
    if (g_stream != nullptr) return true;

    EngineEvent drained;
    while (g_events.pop(drained)) {}
    // Like AAudio's xrun count, drops describe this stream. Resetting here makes fresh-stream
    // contention points independent without requiring a process restart between measurements.
    g_dropped.store(0, std::memory_order_relaxed);
    g_silence.store(false, std::memory_order_relaxed);
    g_pool.silence();
    g_timeline.clear();

    AAudioStreamBuilder *builder = nullptr;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK) return false;

    // EXCLUSIVE asks for the fast mixer path; AAudio quietly falls back to SHARED where
    // the device will not give it, which is reported rather than treated as a failure.
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_EXCLUSIVE);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setDataCallback(builder, dataCallback, nullptr);
    AAudioStreamBuilder_setErrorCallback(builder, errorCallback, nullptr);

    AAudioStream *stream = nullptr;
    const aaudio_result_t opened = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (opened != AAUDIO_OK) {
        LOGW("open failed: %s", AAudio_convertResultToText(opened));
        return false;
    }

    g_sampleRate.store(AAudioStream_getSampleRate(stream));
    // Not started yet, so the callback cannot be running: the one moment the bus is ours to touch.
    g_bus.prepare(AAudioStream_getSampleRate(stream));
    g_space.prepare(AAudioStream_getSampleRate(stream));
    g_echo.prepare(AAudioStream_getSampleRate(stream));
    // Settings survive a reopen in the atomics; forgetting what was applied hands them all over again.
    g_fxAppliedMask = 0;
    g_channels.store(AAudioStream_getChannelCount(stream) >= 2 ? AAudioStream_getChannelCount(stream) : 1);
    {
        const int32_t rate = AAudioStream_getSampleRate(stream);
        const int32_t burst = AAudioStream_getFramesPerBurst(stream);
        if (rate > 0 && burst > 0) {
            g_delayNs.store(static_cast<int64_t>(burst) * 1000000000LL / rate);
        }
    }
    g_busDb = g_outputDb.load(std::memory_order_relaxed);
    g_bus.setOutputDb(g_busDb);
    // Two bursts to start: one being consumed while the next is filled. The callback adds more
    // if this phone turns out to need them (see [g_bufferFrames]).
    {
        const int32_t burst = AAudioStream_getFramesPerBurst(stream);
        const int32_t rate = AAudioStream_getSampleRate(stream);
        const int32_t set = AAudioStream_setBufferSizeInFrames(stream, burst * 2);
        g_burstFrames = burst > 0 ? burst : 1;
        g_bufferFrames = set > 0 ? set : AAudioStream_getBufferSizeInFrames(stream);
        // Whole bursts up to the ceiling, never below where it starts nor past what the stream holds.
        const int32_t ceiling = rate > 0 ? rate * kMaxBufferMs / 1000 : 0;
        int32_t cap = (ceiling + g_burstFrames - 1) / g_burstFrames * g_burstFrames;
        if (cap < g_bufferFrames) cap = g_bufferFrames;
        const int32_t capacity = AAudioStream_getBufferCapacityInFrames(stream);
        if (capacity > 0 && cap > capacity) cap = capacity;
        g_bufferCap = cap;
        g_xruns = AAudioStream_getXRunCount(stream);
    }
    // A new stream has a new callback thread: forget the last one's, and let its hint thread go.
    g_callbackTid.store(0, std::memory_order_relaxed);
    g_callbackFrames.store(0, std::memory_order_relaxed);
    const uint32_t generation = g_streamGeneration.fetch_add(1) + 1;

    const aaudio_result_t started = AAudioStream_requestStart(stream);
    if (started != AAUDIO_OK) {
        LOGW("start failed: %s", AAudio_convertResultToText(started));
        AAudioStream_close(stream);
        return false;
    }

    g_stream = stream;
    LOGI("started rate=%d burst=%d buffer=%d (up to %d) sharing=%s",
         AAudioStream_getSampleRate(stream),
         AAudioStream_getFramesPerBurst(stream),
         g_bufferFrames, g_bufferCap,
         AAudioStream_getSharingMode(stream) == AAUDIO_SHARING_MODE_EXCLUSIVE
             ? "EXCLUSIVE" : "SHARED");

    pthread_t hint;
    if (pthread_create(&hint, nullptr, hintThread,
                       reinterpret_cast<void *>(static_cast<uintptr_t>(generation))) == 0) {
        pthread_detach(hint);
    }
    return true;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeStart(JNIEnv *, jobject) {
    Guard guard(g_streamLock);
    g_shouldRun = true;
    return openLocked() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeStop(JNIEnv *, jobject) {
    Guard guard(g_streamLock);
    // Recorded before the early return, not after it. Stopping while a reconnect is in
    // flight is precisely the case with no stream to close, and it is the case that most
    // needs the intent written down.
    g_shouldRun = false;
    if (g_stream == nullptr) return;
    closeLocked();
    // Safe to touch the pool directly only because close has returned: no callback can be
    // running, so its exclusive ownership of the voices is not being violated.
    g_pool.silence();
    g_timeline.clear();
}

JNIEXPORT jboolean JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeIsRunning(JNIEnv *, jobject) {
    Guard guard(g_streamLock);
    return g_stream != nullptr ? JNI_TRUE : JNI_FALSE;
}

/**
 * Post a note. Called from whichever thread played it, never from the callback.
 *
 * Posts rather than sounds: allocation happens in the callback, which is the only thread
 * allowed to know whether a voice is busy. A zero sample rate means no stream, and a note
 * with nowhere to go is dropped here rather than queued for an engine that may never open.
 */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeNoteOn(
        JNIEnv *, jobject, jint part, jint note, jfloat hz, jfloat velocity) {
    if (g_sampleRate.load() <= 0) return;
    EngineEvent e;
    e.kind = kEventNote;
    e.part = static_cast<uint8_t>(part & (kParts - 1));
    e.note = static_cast<uint8_t>(note & 0x7F);
    e.f0 = hz;
    e.f1 = velocity;
    if (!post(e)) {
        // Counted rather than logged: a log line per drop would be its own denial of service.
        // [nativeDroppedNotes] is how anyone finds out.
        g_dropped.fetch_add(1, std::memory_order_relaxed);
    }
}

/**
 * End a note, if the part it landed on has anywhere to put that (D7).
 *
 * The note number travels rather than a voice handle, because the sequencer does not know which
 * voice took the note and must not be given a way to find out — a handle would be a reference into
 * state that belongs to the callback, which is the thing the queue exists to prevent.
 *
 * Posted to the same FIFO as the Note On, so it cannot overtake it: a gate shorter than one burst
 * still sounds, rather than being cancelled before the note it ends has been allocated.
 */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeNoteOff(
        JNIEnv *, jobject, jint part, jint note) {
    if (g_sampleRate.load() <= 0) return;
    EngineEvent e;
    e.kind = kEventNoteOff;
    e.part = static_cast<uint8_t>(part & (kParts - 1));
    e.note = static_cast<uint8_t>(note & 0x7F);
    if (!post(e)) g_dropped.fetch_add(1, std::memory_order_relaxed);
}

/** Cut every voice sounding on a part (a choke group). Same queue as the notes, so it lands with the note that chokes. */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeChoke(
        JNIEnv *, jobject, jint part) {
    if (g_sampleRate.load() <= 0) return;
    EngineEvent e;
    e.kind = kEventChoke;
    e.part = static_cast<uint8_t>(part & (kParts - 1));
    if (!post(e)) g_dropped.fetch_add(1, std::memory_order_relaxed);
}

/**
 * Move one parameter on one part. Same queue as the notes, and that is the point.
 *
 * A CC that belongs to a note arrives in front of it in the same buffer, so pushing both through
 * one FIFO is what puts the parameter in force before the strike. A second channel for
 * parameters would have raced the note it was setting up.
 */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSetPartParam(
        JNIEnv *, jobject, jint part, jint param, jfloat value) {
    if (g_sampleRate.load() <= 0) return;
    EngineEvent e;
    e.kind = kEventParam;
    e.part = static_cast<uint8_t>(part & (kParts - 1));
    e.param = static_cast<uint8_t>(param);
    e.f0 = value;
    if (!post(e)) g_dropped.fetch_add(1, std::memory_order_relaxed);
}

/**
 * Replace a part wholesale, which is what a project load does.
 *
 * Dropped when no stream is open, like everything else on this path. That is safe rather than
 * lossy because the parts outlive the stream: a disconnect and reopen leaves them exactly as
 * they were, so the only thing that has to publish is whatever opens the engine in the first
 * place.
 */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSetPart(
        JNIEnv *, jobject, jint part, jint points, jfloat rateHz, jfloat valueDrift,
        jfloat durationDrift, jint distribution, jfloat gravity, jlong seed, jfloat level,
        jboolean freeRate, jfloat pan, jfloat send, jfloat echo) {
    if (g_sampleRate.load() <= 0) return;
    EngineEvent e;
    e.kind = kEventPatch;
    e.part = static_cast<uint8_t>(part & (kParts - 1));
    e.points = points;
    e.distribution = static_cast<uint8_t>(distribution);
    e.freeRate = freeRate == JNI_TRUE ? 1 : 0;
    e.seed = seed;
    e.f0 = rateHz;
    e.f1 = valueDrift;
    e.f2 = durationDrift;
    e.f3 = gravity;
    e.f4 = level;
    e.f5 = pan;
    e.f6 = send;
    e.f7 = echo;
    if (!post(e)) g_dropped.fetch_add(1, std::memory_order_relaxed);
}

/**
 * Replace the rest of a part: its amplitude contour, its envelope mode and its two
 * nonlinearities. The other half of a project load.
 *
 * Two calls rather than one of twenty arguments, split where the meaning splits: the first says
 * what a note on this part sounds like, this one says what it becomes and how long it lasts.
 */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSetPartShape(
        JNIEnv *, jobject, jint part, jint points, jfloat rateHz, jfloat valueDrift,
        jfloat durationDrift, jint distribution, jfloat gravity, jlong seed, jboolean sustain,
        jfloat fold, jfloat decimate, jboolean live) {
    if (g_sampleRate.load() <= 0) return;
    EngineEvent e;
    e.kind = kEventShape;
    e.part = static_cast<uint8_t>(part & (kParts - 1));
    e.points = points;
    e.distribution = static_cast<uint8_t>(distribution);
    e.sustain = sustain == JNI_TRUE ? 1 : 0;
    e.live = live == JNI_TRUE ? 1 : 0;
    e.seed = seed;
    e.f0 = rateHz;
    e.f1 = valueDrift;
    e.f2 = durationDrift;
    e.f3 = gravity;
    e.f4 = fold;
    e.f5 = decimate;
    if (!post(e)) g_dropped.fetch_add(1, std::memory_order_relaxed);
}

/**
 * Replace a part's modulator: Walk C, where it points and how far it pulls.
 *
 * The third of three, and the split follows the design rather than any limit on argument counts —
 * a part is three Walks, so publishing one is three calls.
 */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSetPartMod(
        JNIEnv *, jobject, jint part, jint points, jfloat rateHz, jfloat valueDrift,
        jfloat durationDrift, jint distribution, jfloat gravity, jlong seed, jint target,
        jfloat depth, jboolean strikes, jint source) {
    if (g_sampleRate.load() <= 0) return;
    EngineEvent e;
    e.kind = kEventMod;
    e.part = static_cast<uint8_t>(part & (kParts - 1));
    e.points = points;
    e.distribution = static_cast<uint8_t>(distribution);
    e.modTarget = static_cast<uint8_t>(target < 0 ? 0 : target);
    e.strikes = strikes == JNI_TRUE ? 1 : 0;
    e.modSource = static_cast<int8_t>(source < 0 || source > 15 ? -1 : source);
    e.seed = seed;
    e.f0 = rateHz;
    e.f1 = valueDrift;
    e.f2 = durationDrift;
    e.f3 = gravity;
    e.f4 = depth;
    if (!post(e)) g_dropped.fetch_add(1, std::memory_order_relaxed);
}

/**
 * Set what a part *is*: its source, its body and the body's four settings, and MORPH's second seed.
 *
 * The fourth door (docs/voice-engines.md E2): the other three say what each Walk's parameters are,
 * this says what reads them.
 */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSetPartVoice(
        JNIEnv *, jobject, jint part, jint source, jint body, jfloat tune, jfloat decay,
        jfloat damp, jfloat mix, jlong morphSeed) {
    if (g_sampleRate.load() <= 0) return;
    EngineEvent e;
    e.kind = kEventVoice;
    e.part = static_cast<uint8_t>(part & (kParts - 1));
    e.source = static_cast<uint8_t>(source < 0 || source > 255 ? 0 : source);
    e.body = static_cast<uint8_t>(body < 0 || body > 255 ? 0 : body);
    e.seed = morphSeed;
    e.f0 = tune;
    e.f1 = decay;
    e.f2 = damp;
    e.f3 = mix;
    if (!post(e)) g_dropped.fetch_add(1, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSetPartWaveset(
        JNIEnv *, jobject, jint part, jint mode, jfloat amount, jfloat mix) {
    if (g_sampleRate.load() <= 0) return;
    EngineEvent e;
    e.kind = kollatz::kEventWaveset;
    e.part = static_cast<uint8_t>(part & (kParts - 1));
    e.param = static_cast<uint8_t>(mode < 0 || mode >= kollatz::kWavesetCount ? 0 : mode);
    e.f0 = amount;
    e.f1 = mix;
    if (!post(e)) g_dropped.fetch_add(1, std::memory_order_relaxed);
}

/**
 * Set a part's drum machine, its eight controls (normalised) and how much of each one's variation
 * is heard: the fifth door (docs/drum-machines.md M2, M6). Two events, the machine and then its
 * depths, both ahead of any note queued after them. The kind reaches the next note; the controls
 * and depths follow under LIVE.
 */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSetPartMachine(
        JNIEnv *env, jobject, jint part, jint machine, jfloatArray params, jfloatArray vary) {
    if (g_sampleRate.load() <= 0) return;
    float p[kollatz::kMachineParams];
    for (float &v : p) v = 0.5f;
    if (params != nullptr) {
        const jsize n = env->GetArrayLength(params);
        env->GetFloatArrayRegion(params, 0, n < kollatz::kMachineParams ? n : kollatz::kMachineParams, p);
    }
    EngineEvent e;
    e.kind = kollatz::kEventMachine;
    e.part = static_cast<uint8_t>(part & (kParts - 1));
    e.machine = static_cast<uint8_t>(machine < 0 || machine >= kollatz::kMachineZones ? 0 : machine);
    e.f0 = p[0];
    e.f1 = p[1];
    e.f2 = p[2];
    e.f3 = p[3];
    e.f4 = p[4];
    e.f5 = p[5];
    e.f6 = p[6];
    e.f7 = p[7];
    if (!post(e)) g_dropped.fetch_add(1, std::memory_order_relaxed);

    float d[kollatz::kMachineParams];
    for (float &v : d) v = 1.0f;
    if (vary != nullptr) {
        const jsize n = env->GetArrayLength(vary);
        env->GetFloatArrayRegion(vary, 0, n < kollatz::kMachineParams ? n : kollatz::kMachineParams, d);
    }
    EngineEvent depths;
    depths.kind = kollatz::kEventMachineVary;
    depths.part = e.part;
    depths.f0 = d[0];
    depths.f1 = d[1];
    depths.f2 = d[2];
    depths.f3 = d[3];
    depths.f4 = d[4];
    depths.f5 = d[5];
    depths.f6 = d[6];
    depths.f7 = d[7];
    if (!post(depths)) g_dropped.fetch_add(1, std::memory_order_relaxed);
}

/**
 * One hit of [machine] at [params], rendered on the calling thread for the panel to draw: the
 * loudest sample in each of `out.length` equal slices of [seconds], written into [out]. Returns how
 * many seconds the hit sounded for, which can be longer than [seconds].
 *
 * Its own `MachineVoice` on this stack, never the pool's, so it needs no stream and touches nothing
 * the callback owns. A second of 48 kHz costs well under a millisecond, so it can follow a drag.
 */
JNIEXPORT jfloat JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeMachinePreview(
        JNIEnv *env, jobject, jint machine, jfloatArray params, jfloatArray out, jfloat seconds) {
    if (out == nullptr || params == nullptr) return 0.0f;
    const jsize columns = env->GetArrayLength(out);
    if (columns <= 0 || columns > 4096) return 0.0f;
    float p[kollatz::kMachineParams];
    for (float &v : p) v = 0.5f;
    const jsize n = env->GetArrayLength(params);
    env->GetFloatArrayRegion(params, 0, n < kollatz::kMachineParams ? n : kollatz::kMachineParams, p);
    constexpr int32_t kPreviewRate = 48000;
    const float span = seconds > 0.01f ? (seconds < 30.0f ? seconds : 30.0f) : 0.01f;
    const int64_t frames = static_cast<int64_t>(span * kPreviewRate);
    float peaks[4096] = {};
    kollatz::MachineVoice v;
    v.select(static_cast<uint8_t>(machine < 0 || machine >= kollatz::kMachineZones ? 0 : machine), kPreviewRate);
    v.configure(p, 1.0f);
    v.trigger();
    int64_t sounded = 0;
    for (int64_t i = 0; i < frames; i++) {
        const float a = fabsf(v.next());
        const int64_t c = i * columns / frames;
        if (a > peaks[c]) peaks[c] = a;
        if (!v.done()) sounded = i + 1;
    }
    // Past the window, only how long it went on: capped by the machine's own ceiling.
    while (!v.done() && sounded < static_cast<int64_t>(kollatz::kMachineMaxSeconds * kPreviewRate) + kPreviewRate) {
        v.next();
        sounded++;
    }
    env->SetFloatArrayRegion(out, 0, columns, peaks);
    return static_cast<jfloat>(static_cast<double>(sounded) / kPreviewRate);
}

JNIEXPORT jint JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeGuardTrips(JNIEnv *, jobject) {
    return static_cast<jint>(g_guardTrips.load(std::memory_order_relaxed));
}

/** The engine's output level in dB. Stored rather than queued: only the latest value matters. */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSetOutputDb(JNIEnv *, jobject, jfloat db) {
    g_outputDb.store(db, std::memory_order_relaxed);
}

/** One setting of the space or the echo, by [kollatz::FxParam]. Applied by the callback when it moves. */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSetFx(JNIEnv *, jobject, jint id, jfloat value) {
    if (id < 0 || id >= kollatz::kFxCount) return;
    g_fx[id].store(value, std::memory_order_relaxed);
    g_fxAsked.fetch_or(1u << id, std::memory_order_release);
}

/** Which part's Walks the callback should publish, or -1 for none. */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeWatchPart(JNIEnv *, jobject, jint part) {
    g_watchPart.store(part < 0 ? -1 : (part & (kParts - 1)), std::memory_order_relaxed);
}

/**
 * Copies the latest published picture into [out] (kSnapshotFloats long). Returns the sequence number
 * it read, or 0 when nothing consistent was available — nothing published yet, or three torn reads.
 */
JNIEXPORT jint JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSnapshot(JNIEnv *env, jobject, jfloatArray out) {
    if (out == nullptr || env->GetArrayLength(out) < kollatz::kSnapshotFloats) return 0;
    float copy[kollatz::kSnapshotFloats];  // 2.4 KB of the calling thread's stack
    for (int attempt = 0; attempt < 3; attempt++) {
        const uint32_t before = g_snapshotSeq.load(std::memory_order_acquire);
        if (before == 0 || (before & 1u) != 0) continue;
        for (int i = 0; i < kollatz::kSnapshotFloats; i++) {
            copy[i] = g_snapshot[i].load(std::memory_order_relaxed);
        }
        std::atomic_thread_fence(std::memory_order_acquire);
        if (g_snapshotSeq.load(std::memory_order_relaxed) != before) continue;
        env->SetFloatArrayRegion(out, 0, kollatz::kSnapshotFloats, copy);
        return static_cast<jint>(before);
    }
    return 0;
}

/** The loudest output sample since the last call, and resets it. For a meter. */
JNIEXPORT jfloat JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeTakePeak(JNIEnv *, jobject) {
    return g_peak.exchange(0.0f, std::memory_order_relaxed);
}

/** Each part's loudest sample since the last call into [out] (kParts long), and resets them. */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeTakePartPeaks(JNIEnv *env, jobject, jfloatArray out) {
    if (out == nullptr || env->GetArrayLength(out) < kParts) return;
    float copy[kParts];
    for (int k = 0; k < kParts; k++) copy[k] = g_partPeaks[k].exchange(0.0f, std::memory_order_relaxed);
    env->SetFloatArrayRegion(out, 0, kParts, copy);
}

/**
 * Copies the watched part's latest published trace into [out] (kTraceFrames long), oldest sample
 * first. Returns the sequence number it read, or 0 when nothing consistent was available.
 */
JNIEXPORT jint JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeTrace(JNIEnv *env, jobject, jfloatArray out) {
    if (out == nullptr || env->GetArrayLength(out) < kollatz::kTraceFrames) return 0;
    float copy[kollatz::kTraceFrames];  // 4 KB of the calling thread's stack
    for (int attempt = 0; attempt < 3; attempt++) {
        const uint32_t before = g_traceSeq.load(std::memory_order_acquire);
        if (before == 0 || (before & 1u) != 0) continue;
        for (int i = 0; i < kollatz::kTraceFrames; i++) {
            copy[i] = g_trace[i].load(std::memory_order_relaxed);
        }
        std::atomic_thread_fence(std::memory_order_acquire);
        if (g_traceSeq.load(std::memory_order_relaxed) != before) continue;
        env->SetFloatArrayRegion(out, 0, kollatz::kTraceFrames, copy);
        return static_cast<jint>(before);
    }
    return 0;
}

JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSilence(JNIEnv *, jobject) {
    // A flag rather than a queue entry, so panic is the one thing that cannot be dropped
    // by a full queue. The callback consumes it before it drains.
    g_silence.store(true, std::memory_order_release);
}

JNIEXPORT jint JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeSampleRate(JNIEnv *, jobject) {
    return g_sampleRate.load();
}

JNIEXPORT jint JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeFramesPerBurst(JNIEnv *, jobject) {
    Guard guard(g_streamLock);
    return g_stream ? AAudioStream_getFramesPerBurst(g_stream) : 0;
}

JNIEXPORT jint JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeXRuns(JNIEnv *, jobject) {
    Guard guard(g_streamLock);
    return g_stream ? AAudioStream_getXRunCount(g_stream) : 0;
}

JNIEXPORT jint JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeDroppedNotes(JNIEnv *, jobject) {
    return static_cast<jint>(g_dropped.load(std::memory_order_relaxed));
}

/**
 * How long until a note started now is heard, in nanoseconds: until the first frame the next
 * callback writes reaches the output, by the stream's own presentation timestamp. That frame's
 * index is the count written so far, and the timestamp says when an earlier frame was or will be
 * presented, so the difference in frames at the stream's rate carries it forward.
 *
 * What Ableton Link needs, which says when a beat is heard, not when it is computed: the
 * sequencer plays a beat this much early. 0 with no stream, or before the first timestamp,
 * which AAudio has only once the stream has been running a little.
 *
 * Off the audio thread, under the stream lock like every other reader of the stream.
 */
JNIEXPORT jlong JNICALL
Java_com_atomoutput_kollatz_audio_AudioEngine_nativeOutputLatencyNs(JNIEnv *, jobject) {
    Guard guard(g_streamLock);
    if (g_stream == nullptr) return 0;
    int64_t presentedFrame = 0;
    int64_t presentedNs = 0;
    if (AAudioStream_getTimestamp(g_stream, CLOCK_MONOTONIC, &presentedFrame, &presentedNs) != AAUDIO_OK) {
        return 0;
    }
    const int64_t rate = AAudioStream_getSampleRate(g_stream);
    if (rate <= 0) return 0;
    const int64_t written = AAudioStream_getFramesWritten(g_stream);
    timespec now{};
    clock_gettime(CLOCK_MONOTONIC, &now);
    const int64_t nowNs = static_cast<int64_t>(now.tv_sec) * 1000000000LL + now.tv_nsec;
    const int64_t heardNs = presentedNs + (written - presentedFrame) * 1000000000LL / rate;
    return heardNs > nowNs ? static_cast<jlong>(heardNs - nowNs) : 0;
}

} // extern "C"
