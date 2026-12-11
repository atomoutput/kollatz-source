package com.atomoutput.kollatz.audio

/**
 * The instrument's internal voice, as the rest of the app sees it.
 *
 * Deliberately thin: this is a door, not a design. Everything that decides *what* to play
 * stays in Kotlin, on the sequencer's side of the seam, and reaches the native engine only
 * as "sound this note now". The engine cannot see the sequencer, the patch, or the clock.
 *
 * **Silence is free, and that is a constraint rather than an optimisation.** The stream is
 * not opened until something is routed inward, so a session driving only external gear
 * pays nothing — no callback, no audio thread, no wakelock. See
 * [com.atomoutput.kollatz.data.MidiDestination].
 *
 * Every method is safe to call whether or not the native library loaded. A device that
 * cannot load it — an ABI nobody built for, a stripped install — keeps a working MIDI
 * sequencer instead of a crash, which is the whole reason [available] exists rather than
 * an exception.
 */
object AudioEngine {

    /** The engine's parts, one per MIDI channel. Mirrors `kParts` in `cpp/parts.h`. */
    const val PARTS = 16

    /** Samples in a [trace]: about 21 ms at 48 kHz. **Mirrors `kTraceFrames` in `cpp/parts.h`.** */
    const val TRACE_FRAMES = 1024

    /** False when the native library could not be loaded; every call is then a no-op. */
    val available: Boolean = try {
        System.loadLibrary("kollatz_audio")
        true
    } catch (e: UnsatisfiedLinkError) {
        false
    }

    /** Opens the stream. Idempotent; returns false when audio is unavailable. */
    fun start(): Boolean = available && nativeStart()

    /** Closes the stream and drops every sounding voice. Idempotent. */
    fun stop() {
        if (available) nativeStop()
    }

    val isRunning: Boolean get() = available && nativeIsRunning()

    /**
     * Sound one note.
     *
     * Non-blocking and safe from any thread: the note is posted to a lock-free queue the
     * audio callback drains, so this never waits on the audio thread and never allocates.
     * That matters because [com.atomoutput.kollatz.midi.MidiController] calls it from the
     * sequencer's hot path on purpose.
     *
     * @param part which of the sixteen voices, which is the MIDI channel the note arrived on.
     *   A channel is the only address a note carries, so it is the only address a part can have.
     * @param note the MIDI note number, carried so that [noteOff] can find this voice again. Not
     *   used for pitch — the engine has no opinion about tuning and takes [hz] for that.
     * @param hz pitch. The caller converts from whatever it is holding — a MIDI note, a
     *   Walk's value — because the engine has no opinion about tuning.
     * @param velocity 0..1
     */
    fun noteOn(part: Int, note: Int, hz: Float, velocity: Float) {
        if (available) {
            nativeNoteOn(part and 0x0F, note and 0x7F, hz, velocity.coerceIn(0f, 1f))
        }
    }

    /**
     * End a note.
     *
     * What it does depends on the part: a ONE-SHOT part throws it away exactly as the Volca does,
     * while a SUSTAIN part has been holding on the last breakpoint of its contour waiting for it.
     * The engine decides, because the envelope mode lives with the part.
     *
     * Travels the same lock-free queue as [noteOn] and so cannot overtake it. A gate shorter than
     * one audio burst still sounds rather than cancelling a note that has not been struck yet.
     */
    fun noteOff(part: Int, note: Int) {
        if (available) nativeNoteOff(part and 0x0F, note and 0x7F)
    }

    /**
     * Cut every voice sounding on [part], over a few milliseconds: what a choke group does when
     * another of its parts is struck. Queued like [noteOn], so it lands with the note that chokes.
     */
    fun choke(part: Int) {
        if (available) nativeChoke(part and 0x0F)
    }

    /**
     * Move one parameter on one part.
     *
     * **[value] is normalised 0..1 and the engine maps it**, which is deliberate and is the whole
     * reason a 7-bit CC and a continuous gesture from a knob can share this one door. The mapping
     * a rate needs depends on whether the part takes its pitch from the note, and that is known
     * on the engine's side of the queue rather than the sender's — so putting the curve there
     * means there is exactly one of it.
     *
     * Goes through the same lock-free queue as the notes, in order. That is what makes a p-lock
     * work: `MidiController` merges a step's parameter setup and its note into one transaction,
     * so the parameter is drained and applied before the note it belongs to is struck.
     *
     * @param param one of [com.atomoutput.kollatz.data.EngineParam]'s values.
     */
    fun setPartParam(part: Int, param: Int, value: Float) {
        if (available) nativeSetPartParam(part and 0x0F, param, value.coerceIn(0f, 1f))
    }

    /**
     * Replace a part wholesale. What loading a project does.
     *
     * Silently dropped when no stream is open, which is safe rather than lossy: parts outlive the
     * stream, so a disconnect and reopen finds them as they were, and the only thing that has to
     * publish is whatever opened the engine.
     *
     * Takes the fields rather than the data class so that this file keeps knowing nothing about
     * the patch — the same reason `noteOn` takes hertz and not a MIDI note.
     */
    @Suppress("LongParameterList")
    fun setPart(
        part: Int,
        points: Int,
        rateHz: Float,
        valueDrift: Float,
        durationDrift: Float,
        distribution: Int,
        gravity: Float,
        seed: Long,
        level: Float,
        freeRate: Boolean,
        pan: Float = 0f,
        send: Float = 0f,
        echoSend: Float = 0f
    ) {
        if (!available) return
        nativeSetPart(
            part and 0x0F, points, rateHz, valueDrift, durationDrift,
            distribution, gravity, seed, level, freeRate,
            pan.coerceIn(-1f, 1f), send.coerceIn(0f, 1f), echoSend.coerceIn(0f, 1f)
        )
    }

    /**
     * One setting of the space or the echo: [id] is one of [com.atomoutput.kollatz.data.FxParam],
     * [value] in the setting's own units (seconds, dB, hertz, 0..1, an index). Stored natively
     * rather than queued — only the latest value of a setting matters — and survives the stream
     * closing, so a reopen finds the effects as they were.
     */
    fun setFx(id: Int, value: Float) {
        if (available) nativeSetFx(id, value)
    }

    /**
     * Replace the rest of a part: its amplitude contour, its envelope mode and its two
     * nonlinearities. The other half of a project load.
     *
     * Split from [setPart] where the meaning splits — that one says what a note on this part
     * sounds like, this one says what it becomes and how long it lasts — rather than passing
     * twenty arguments through one door.
     */
    @Suppress("LongParameterList")
    fun setPartShape(
        part: Int,
        points: Int,
        rateHz: Float,
        valueDrift: Float,
        durationDrift: Float,
        distribution: Int,
        gravity: Float,
        seed: Long,
        sustain: Boolean,
        fold: Float,
        decimate: Float,
        live: Boolean = true
    ) {
        if (!available) return
        nativeSetPartShape(
            part and 0x0F, points, rateHz, valueDrift, durationDrift,
            distribution, gravity, seed, sustain, fold.coerceIn(0f, 1f), decimate.coerceIn(0f, 1f),
            live
        )
    }

    /**
     * Replace a part's modulator: Walk C, where it points and how far it pulls.
     *
     * The third of three publish calls, and the split follows the design rather than any limit on
     * argument counts — a part is three Walks, so publishing one is three calls.
     *
     * @param target one of [com.atomoutput.kollatz.data.ModDestination]'s ordinals. Out of range lands
     *   on NONE rather than on whatever the engine's switch would have fallen through to.
     * @param depth signed, -1..1. Zero is off and the sign inverts the modulation.
     * @param strikes each of Walk C's crossings restarts the contour. See `InternalPart.modStrikes`.
     */
    @Suppress("LongParameterList")
    fun setPartMod(
        part: Int,
        points: Int,
        rateHz: Float,
        valueDrift: Float,
        durationDrift: Float,
        distribution: Int,
        gravity: Float,
        seed: Long,
        target: Int,
        depth: Float,
        strikes: Boolean = false,
        source: Int = -1
    ) {
        if (!available) return
        nativeSetPartMod(
            part and 0x0F, points, rateHz, valueDrift, durationDrift,
            distribution, gravity, seed, target, depth.coerceIn(-1f, 1f), strikes,
            if (source in 0..15) source else -1
        )
    }

    /**
     * Set what a part *is*: which source reads its first Walk, which body it plays into, the
     * body's four settings (normalised) and MORPH's second seed.
     *
     * The fourth of four publish calls (docs/voice-engines.md E2). The other three say what each
     * Walk's parameters are; this says what reads them. Reaches the next note only, like `points`.
     *
     * @param source one of [com.atomoutput.kollatz.data.VoiceSource]'s ordinals.
     * @param body one of [com.atomoutput.kollatz.data.VoiceBody]'s ordinals.
     */
    @Suppress("LongParameterList")
    fun setPartVoice(
        part: Int,
        source: Int,
        body: Int,
        tune: Float,
        decay: Float,
        damp: Float,
        mix: Float,
        morphSeed: Long
    ) {
        if (!available) return
        nativeSetPartVoice(
            part and 0x0F, source, body, tune.coerceIn(0f, 1f), decay.coerceIn(0f, 1f),
            damp.coerceIn(0f, 1f), mix.coerceIn(0f, 1f), morphSeed
        )
    }

    /**
     * Set a part's drum machine and its eight controls, normalised (docs/drum-machines.md). The fifth
     * publish call: the machine plays instead of the source and the contour, so it is a fifth meaning.
     * The kind reaches the next note; the controls follow under LIVE.
     *
     * @param machine one of [com.atomoutput.kollatz.data.DrumMachine]'s ordinals.
     * @param vary how much of each control's hit-to-hit variation is heard, 0 to 1 (M6).
     */
    fun setPartMachine(part: Int, machine: Int, params: FloatArray, vary: FloatArray) {
        if (available) nativeSetPartMachine(part and 0x0F, machine, params, vary)
    }

    /**
     * One hit of [machine] at [params], drawn from silence on this thread: the loudest sample in each
     * of [into]'s slices of [seconds]. Returns how long the hit sounded, in seconds, or -1 when there
     * is no native library to render it (a JVM test, a device the library would not load on).
     *
     * Needs no stream: it renders its own voice and never touches the engine's.
     */
    fun machinePreview(machine: Int, params: FloatArray, into: FloatArray, seconds: Float): Float =
        if (available && into.isNotEmpty()) nativeMachinePreview(machine, params, into, seconds) else -1f

    /** Publish mode, shape and mix together, ahead of the next queued note. */
    fun setPartWaveset(part: Int, mode: Int, amount: Float, mix: Float) {
        if (available) nativeSetPartWaveset(part and 0x0F, mode, amount, mix)
    }

    /** Chaotic-source restarts since the engine pool was made; used by the debug probe. */
    val guardTrips: Int get() = if (available) nativeGuardTrips() else 0

    /**
     * The engine's output level in dB, before its saturator. Stored natively rather than queued —
     * only the latest value matters — and applied by the callback when it moves.
     */
    fun setOutputDb(db: Float) {
        if (available) nativeSetOutputDb(db)
    }

    /**
     * The loudest output sample since the last call, 0..1, and resets it. For a meter: poll at
     * frame rate and the value is that frame's peak. Zero when the stream is not open.
     */
    fun takePeak(): Float = if (available) nativeTakePeak() else 0f

    /**
     * Each part's loudest sample since the last call into [into] (at least sixteen long), and
     * resets them: the sum of the part's voices at its level, before pan, so above 1 the part alone
     * is over full scale. For the mix meters, polled at frame rate. Zeros when there is no engine.
     */
    fun takePartPeaks(into: FloatArray) {
        if (available && into.size >= PARTS) nativeTakePartPeaks(into) else into.fill(0f)
    }

    /**
     * The watched part's last [TRACE_FRAMES] output samples, oldest first, copied into [into];
     * published with its picture (see [watchPart]). Returns a sequence number that changes with
     * every publish, or 0 when nothing consistent is available.
     */
    fun trace(into: FloatArray): Int =
        if (available && into.size >= TRACE_FRAMES) nativeTrace(into) else 0

    /**
     * Ask the callback to publish [part]'s three Walks about thirty times a second, or stop with -1.
     * Nothing is published while nobody is watching.
     */
    fun watchPart(part: Int) {
        if (available) nativeWatchPart(part)
    }

    /**
     * The latest published picture of the watched part, copied into [into] (at least
     * [PartPicture.FLOATS] long). Returns a sequence number that changes with every publish, or 0
     * when nothing consistent is available — the stream is closed, nothing is watched yet, or the
     * read was torn three times running.
     */
    fun snapshot(into: FloatArray): Int =
        if (available && into.size >= PartPicture.FLOATS) nativeSnapshot(into) else 0

    /** Drops every sounding voice without closing the stream. The engine's half of PANIC. */
    fun silence() {
        if (available) nativeSilence()
    }

    /** What the device actually gave us, or 0 when the stream is not open. */
    val sampleRate: Int get() = if (available) nativeSampleRate() else 0

    /** Frames per callback — the deadline, in the only unit that matters. */
    val framesPerBurst: Int get() = if (available) nativeFramesPerBurst() else 0

    /** Under-runs since the stream opened. Cumulative, as the platform reports it. */
    val xRuns: Int get() = if (available) nativeXRuns() else 0

    /**
     * Events discarded because the queue into the callback was full since this stream opened.
     *
     * Should remain zero: the ring absorbs the debug probe's whole 400-event contention burst,
     * and normal sequencing is far below that. It is exposed because a dropped note or parameter
     * is otherwise indistinguishable from a sequencer bug, and this is the only place that knows.
     */
    val droppedNotes: Int get() = if (available) nativeDroppedNotes() else 0

    /**
     * How long a note started now takes to be heard, in nanoseconds, by the stream's own
     * timestamp: what Ableton Link's timing leads by. 0 while stopped, and in the first moments of
     * a stream, before the platform has a timestamp to give.
     */
    val outputLatencyNs: Long get() = if (available) nativeOutputLatencyNs() else 0L

    private external fun nativeStart(): Boolean
    private external fun nativeStop()
    private external fun nativeIsRunning(): Boolean
    private external fun nativeNoteOn(part: Int, note: Int, hz: Float, velocity: Float)
    private external fun nativeNoteOff(part: Int, note: Int)
    private external fun nativeChoke(part: Int)
    private external fun nativeSetPartParam(part: Int, param: Int, value: Float)

    @Suppress("LongParameterList")
    private external fun nativeSetPart(
        part: Int,
        points: Int,
        rateHz: Float,
        valueDrift: Float,
        durationDrift: Float,
        distribution: Int,
        gravity: Float,
        seed: Long,
        level: Float,
        freeRate: Boolean,
        pan: Float,
        send: Float,
        echoSend: Float
    )
    private external fun nativeSetFx(id: Int, value: Float)
    @Suppress("LongParameterList")
    private external fun nativeSetPartShape(
        part: Int,
        points: Int,
        rateHz: Float,
        valueDrift: Float,
        durationDrift: Float,
        distribution: Int,
        gravity: Float,
        seed: Long,
        sustain: Boolean,
        fold: Float,
        decimate: Float,
        live: Boolean
    )
    @Suppress("LongParameterList")
    private external fun nativeSetPartMod(
        part: Int,
        points: Int,
        rateHz: Float,
        valueDrift: Float,
        durationDrift: Float,
        distribution: Int,
        gravity: Float,
        seed: Long,
        target: Int,
        depth: Float,
        strikes: Boolean,
        source: Int
    )
    @Suppress("LongParameterList")
    private external fun nativeSetPartVoice(
        part: Int,
        source: Int,
        body: Int,
        tune: Float,
        decay: Float,
        damp: Float,
        mix: Float,
        morphSeed: Long
    )
    private external fun nativeSetPartWaveset(part: Int, mode: Int, amount: Float, mix: Float)
    private external fun nativeSetPartMachine(part: Int, machine: Int, params: FloatArray, vary: FloatArray)
    private external fun nativeMachinePreview(machine: Int, params: FloatArray, into: FloatArray, seconds: Float): Float
    private external fun nativeGuardTrips(): Int
    private external fun nativeWatchPart(part: Int)
    private external fun nativeSnapshot(into: FloatArray): Int
    private external fun nativeSetOutputDb(db: Float)
    private external fun nativeTakePeak(): Float
    private external fun nativeTakePartPeaks(into: FloatArray)
    private external fun nativeTrace(into: FloatArray): Int
    private external fun nativeSilence()
    private external fun nativeSampleRate(): Int
    private external fun nativeFramesPerBurst(): Int
    private external fun nativeXRuns(): Int
    private external fun nativeDroppedNotes(): Int
    private external fun nativeOutputLatencyNs(): Long
}
