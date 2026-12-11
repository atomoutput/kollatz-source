// Ableton Link for the sequencer: tempo, beat and phase shared with other apps on the network.
//
// A library of its own, apart from kollatz_audio. Link and the Asio it runs on need C++
// exceptions, which the audio engine is built without on purpose, and Link opens sockets and
// starts threads, which nothing should do until someone switches it on. Loading this library
// is that moment: the Kotlin side loads it the first time Link is enabled.
//
// Nothing here runs on the audio thread. The sequencer steps from its own thread, so every call
// uses the app session state (thread-safe, not realtime-safe), never the audio one.
//
// Times cross JNI as System.nanoTime nanoseconds. Link is built on CLOCK_MONOTONIC, the clock
// System.nanoTime reads on Android, rather than the CLOCK_MONOTONIC_RAW its Linux platform
// defaults to. Then a Link time is a nanoTime divided by a thousand, with no offset to measure
// and keep current between two clocks.

#include <jni.h>

#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <new>

#include <ableton/Link.hpp>

namespace {

using Clock = ableton::platforms::linux_::ClockMonotonic;
using Session = ableton::BasicLink<Clock>;
using std::chrono::microseconds;

// What changed since the last await, as bits: see LinkSession.kt.
constexpr jint PEERS = 1;
constexpr jint TEMPO = 2;
constexpr jint START_STOP = 4;

microseconds micros(jlong ns) { return microseconds(ns / 1000); }
jlong nanos(microseconds us) { return static_cast<jlong>(us.count()) * 1000; }

/**
 * One Link instance and a way to wait for it to change. Link reports peers, tempo and start/stop
 * on a thread of its own; [await] lets a Kotlin thread sleep until one of them does, rather than
 * asking many times a second.
 */
struct Host {
    explicit Host(double bpm) : link(bpm) {
        link.setNumPeersCallback([this](std::size_t) { raise(PEERS); });
        link.setTempoCallback([this](double) { raise(TEMPO); });
        link.setStartStopCallback([this](bool) { raise(START_STOP); });
    }

    void raise(jint bit) {
        {
            std::lock_guard<std::mutex> lock(mutex);
            events |= bit;
        }
        changed.notify_all();
    }

    jint await(jint ms) {
        std::unique_lock<std::mutex> lock(mutex);
        changed.wait_for(lock, std::chrono::milliseconds(ms), [this] { return events != 0; });
        const jint got = events;
        events = 0;
        return got;
    }

    std::mutex mutex;
    std::condition_variable changed;
    jint events = 0;
    // Last, so it is destroyed first: its thread may still be calling [raise] until then.
    Session link;
};

Host *host(jlong handle) { return reinterpret_cast<Host *>(handle); }

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeCreate(JNIEnv *, jobject, jdouble bpm) {
    try {
        return reinterpret_cast<jlong>(new Host(bpm));
    } catch (...) {
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeEnable(JNIEnv *, jobject, jlong h, jboolean on) {
    host(h)->link.enable(on == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeSyncStartStop(JNIEnv *, jobject, jlong h, jboolean on) {
    host(h)->link.enableStartStopSync(on == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativePeers(JNIEnv *, jobject, jlong h) {
    return static_cast<jint>(host(h)->link.numPeers());
}

JNIEXPORT jint JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeAwait(JNIEnv *, jobject, jlong h, jint ms) {
    return host(h)->await(ms);
}

/** The session at [atNs]: tempo, beat, phase in [quantum], and whether it is playing (1 or 0). */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeRead(
        JNIEnv *env, jobject, jlong h, jlong atNs, jdouble quantum, jdoubleArray out) {
    const auto state = host(h)->link.captureAppSessionState();
    const jdouble values[4] = {
        state.tempo(),
        state.beatAtTime(micros(atNs), quantum),
        state.phaseAtTime(micros(atNs), quantum),
        state.isPlaying() ? 1.0 : 0.0,
    };
    env->SetDoubleArrayRegion(out, 0, 4, values);
}

JNIEXPORT jlong JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeTimeAtBeat(
        JNIEnv *, jobject, jlong h, jdouble beat, jdouble quantum) {
    return nanos(host(h)->link.captureAppSessionState().timeAtBeat(beat, quantum));
}

JNIEXPORT jlong JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativePlayingSince(JNIEnv *, jobject, jlong h) {
    return nanos(host(h)->link.captureAppSessionState().timeForIsPlaying());
}

JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeSetTempo(
        JNIEnv *, jobject, jlong h, jdouble bpm, jlong atNs) {
    auto &link = host(h)->link;
    auto state = link.captureAppSessionState();
    state.setTempo(bpm, micros(atNs));
    link.commitAppSessionState(state);
}

/** Beat [beat] at [atNs], or, with others in the session, at the next time with its phase. */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeRequestBeat(
        JNIEnv *, jobject, jlong h, jdouble beat, jlong atNs, jdouble quantum) {
    auto &link = host(h)->link;
    auto state = link.captureAppSessionState();
    state.requestBeatAtTime(beat, micros(atNs), quantum);
    link.commitAppSessionState(state);
}

/** As [nativeRequestBeat], and the session starts playing then: for start/stop sync. */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeStart(
        JNIEnv *, jobject, jlong h, jdouble beat, jlong atNs, jdouble quantum) {
    auto &link = host(h)->link;
    auto state = link.captureAppSessionState();
    state.setIsPlayingAndRequestBeatAtTime(true, micros(atNs), beat, quantum);
    link.commitAppSessionState(state);
}

/** Another app started the session: [beat] falls where it started, in phase. */
JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeJoinStart(
        JNIEnv *, jobject, jlong h, jdouble beat, jdouble quantum) {
    auto &link = host(h)->link;
    auto state = link.captureAppSessionState();
    state.requestBeatAtStartPlayingTime(beat, quantum);
    link.commitAppSessionState(state);
}

JNIEXPORT void JNICALL
Java_com_atomoutput_kollatz_engine_LinkSession_nativeStop(JNIEnv *, jobject, jlong h, jlong atNs) {
    auto &link = host(h)->link;
    auto state = link.captureAppSessionState();
    state.setIsPlaying(false, micros(atNs));
    link.commitAppSessionState(state);
}

} // extern "C"
