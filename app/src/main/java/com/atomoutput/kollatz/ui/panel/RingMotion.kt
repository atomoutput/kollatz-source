package com.atomoutput.kollatz.ui.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import com.atomoutput.kollatz.engine.LoopClock
import com.atomoutput.kollatz.engine.LoopHit
import kotlinx.coroutines.channels.Channel
import kotlin.math.abs
import kotlin.math.exp

/**
 * What makes the ring move, kept apart from the drawing so it can be checked without a screen.
 *
 * Motion on the ring is information, never ornament:
 * - every loop's playhead glides at that loop's own rate, so clock divisions, polymeters and
 *   direction are seen drifting against each other rather than read off a number;
 * - a step flashes white as it sounds, once per retrig, and its sound ripples outward, further
 *   the harder it was struck;
 * - a value grows or shrinks to where it was set; a removed step collapses in red;
 * - a new layer, another track or a whole new pattern sweeps round the ring from the downbeat;
 * - a shifted loop turns; a loop given a new length opens or closes its wedges;
 * - the transport's start pings out from the centre, and a stopped playhead fades where it stood.
 *
 * When nothing plays and nothing changes nothing is drawn: a still ring asks for no frames.
 */
internal object RingMotion {

    /** The longest a hit's flash lasts; on fast steps it is shorter, so one hit never blurs into the next. */
    const val FLASH_NS = 260_000_000L

    /** The shortest a flash is allowed to be, however fast the steps, so it is still seen. */
    const val FLASH_MIN_NS = 70_000_000L

    /** How long a hit's ripple takes to travel out and vanish. */
    const val RIPPLE_NS = 420_000_000L

    /** The time constant values, lengths, turns and the selection ease with. */
    const val EASE_NS = 55_000_000L

    /** How long a new layer, track or pattern takes to sweep round the ring. */
    const val SWEEP_NS = 180_000_000L

    /** The transport's start: a ring out from the centre. */
    const val PING_NS = 480_000_000L

    /** How long a stopped playhead takes to fade where it stood. */
    const val FADE_NS = 260_000_000L

    /** Closer than this, an eased value has arrived. */
    const val SETTLED = 0.002f

    /** [current] eased toward [target] over [dtNs], with time constant [tauNs]: the same path at any frame rate. */
    fun ease(current: Float, target: Float, dtNs: Long, tauNs: Long = EASE_NS): Float {
        if (dtNs <= 0L) return current
        val next = current + (target - current) * (1f - exp(-dtNs.toFloat() / tauNs))
        return if (abs(target - next) < SETTLED) target else next
    }

    /** A flash's strength, 1 at the hit to 0 after [lengthNs]: sharp at first, then slow, as a struck thing rings. */
    fun decay(sinceNs: Long, lengthNs: Long): Float {
        if (sinceNs < 0L || lengthNs <= 0L || sinceNs >= lengthNs) return 0f
        val x = 1f - sinceNs.toFloat() / lengthNs
        return x * x
    }

    /** How long a flash lasts on a step [stepNs] long: a little longer than the step, within bounds. */
    fun flashLength(stepNs: Long): Long =
        if (stepNs <= 0L) FLASH_NS else (stepNs * 14 / 10).coerceIn(FLASH_MIN_NS, FLASH_NS)

    /**
     * The flash of a step struck [sinceNs] ago, on a step [stepNs] long, that retriggers [retrigs]
     * times: each retrig strikes it again, so a roll is seen as a roll.
     */
    fun flash(sinceNs: Long, stepNs: Long, retrigs: Int): Float {
        if (sinceNs < 0L) return 0f
        val n = retrigs.coerceIn(1, 8)
        if (n > 1 && stepNs > 0L && sinceNs < stepNs) {
            val each = stepNs / n
            if (each > 0L) return decay(sinceNs % each, minOf(flashLength(each), each))
        }
        return decay(sinceNs, flashLength(stepNs))
    }

    /** The ease-out a ripple travels with: fast away from the step, slowing as it goes. */
    fun outward(e: Float): Float {
        val x = 1f - e.coerceIn(0f, 1f)
        return 1f - x * x * x
    }

    /**
     * By how many steps [after] is [before] turned, over their first [n]: 1 when every step moved a
     * step later, -1 a step earlier, null when it is anything else, or nothing changed.
     */
    fun turn(before: FloatArray, after: FloatArray, n: Int): Int? {
        if (n < 2 || before.size < n || after.size < n) return null
        if ((0 until n).all { before[it] == after[it] }) return null
        if ((0 until n).all { after[(it + 1) % n] == before[it] }) return 1
        if ((0 until n).all { after[it] == before[(it + 1) % n] }) return -1
        return null
    }

    /** The way round from [from] to [to] on a loop of [n] that is shortest, as a signed distance. */
    fun shortest(from: Float, to: Float, n: Int): Float {
        if (n <= 0) return to - from
        var d = (to - from) % n
        if (d > n / 2f) d -= n
        if (d < -n / 2f) d += n
        return d
    }
}

/**
 * One loop's playhead, following the [LoopClock] the sequencer publishes for it: where it is
 * between steps, which step it is in, and when it crosses into a new one. Exact for every clock
 * division and tempo, because the clock is the sequencer's own; see [LoopClock] for why timing the
 * step numbers as they arrived was not. It moves on the grid: swing and micro-timing move a note,
 * and its flash ([LoopHit]), not the head.
 */
internal class Playhead {
    /** Where the head is, in steps from the loop's start, or -1 without a clock. */
    var position = -1f
        private set

    /** The step it is in, or -1 without a clock. */
    var step = -1
        private set

    /** How long the loop's steps last, for spacing a retrig's flashes. */
    var stepNs = 0L
        private set

    /** 1 forward, -1 backward: which way its trail points. */
    var direction = 0
        private set

    /** Follows [clock] to [now]; true when the head has just crossed into a new step. */
    fun follow(clock: LoopClock?, now: Long): Boolean {
        if (clock == null || clock.count <= 0) {
            position = -1f; step = -1; stepNs = 0L; direction = 0
            return false
        }
        position = clock.position(now)
        stepNs = clock.stepNs
        direction = clock.direction
        val cell = clock.cell(now)
        if (cell == step) return false
        step = cell
        return true
    }
}

/**
 * The ring's moving state: playheads, hits, eased values, the turn, the length, the selection and
 * the finger. The composition hands it targets ([retarget]) and inputs; [run] steps it on frame
 * ticks while anything is moving, and then sleeps until it is woken.
 *
 * Drawing reads [frame], so a tick redraws the ring without recomposing anything.
 */
internal class RingAnimator {
    /** The time of the last tick: read by the drawing, so each tick redraws. */
    val frame = mutableLongStateOf(0L)

    /** What the finger on the ring is doing, decided where it landed; null without one. */
    var touchKind by mutableStateOf<RingTouch.Stroke?>(null)
        private set

    /** Whether the finger has moved, so a stroke is being drawn. */
    var dragging by mutableStateOf(false)
        private set

    /** How far from the centre the finger is, in pixels. */
    var touchRadius = 0f
        private set

    /** The step the stroke last changed, whose value the centre shows; -1 before it changes one. */
    var strokeStep by mutableIntStateOf(-1)
        private set

    /** The stroke changed [step]. */
    fun stroked(step: Int) { strokeStep = step }

    // ---- inputs, refreshed by the composition ----

    var playing = false
    /** Each track's loop length. */
    var counts: IntArray = IntArray(0)
    /** The step each track last really played, from the sequencer (see [LoopHit]); null before any. */
    var hitOf: (track: Int) -> LoopHit? = { null }
    /** Each track's clock, from the sequencer; null while it is not playing. */
    var clockOf: (track: Int) -> LoopClock? = { null }
    /** A lane drawn on the ring: its clock, and whether a lane step lights as the head passes it. */
    var laneClock: () -> LoopClock? = { null }
    var laneLights: (Int) -> Boolean = { false }
    /** The edited track's extra playheads (HEADS 1–3): where each is, and what each last played. */
    var headClockOf: (head: Int) -> LoopClock? = { null }
    var headHitOf: (head: Int) -> LoopHit? = { null }

    // ---- playheads and hits ----

    val heads = Array(TRACKS) { Playhead() }
    val lane = Playhead()
    /** The edited track's extra playheads, kept under [HEAD0] onwards. */
    val extra = Array(EXTRA_HEADS) { Playhead() }
    private val hitAt = LongArray(SLOTS) { NEVER }
    private val hitStep = IntArray(SLOTS) { -1 }
    private val hitVelocity = FloatArray(SLOTS)
    private val hitRetrigs = IntArray(SLOTS) { 1 }
    /** The last hit flashed under each index, so one hit is not flashed twice. */
    private val lastHit = LongArray(SLOTS) { -1L }
    private val lastPosition = FloatArray(SLOTS) { -1f }
    private val fadePosition = FloatArray(SLOTS) { -1f }
    private var wasPlaying = false
    /** How far the start ping has run, or -1 without one. Counted in frames' time, so a stalled start delays it rather than skipping it. */
    private var pingRun = -1L
    private var stopAt = NEVER

    // ---- eased values ----

    /** Each step's drawn depth, 0..1, easing to [target]. */
    val depth = FloatArray(STEPS)
    private val target = FloatArray(STEPS)
    /** Whether each step is on: a step drawn but no longer on is collapsing. */
    val active = BooleanArray(STEPS)
    /** Whether a collapsing step was removed (red) rather than left behind by a change of track or length. */
    val removed = BooleanArray(STEPS)
    private val previous = FloatArray(STEPS) { -1f }
    private var key: Any? = null
    private var count = 0
    private var slots = 0
    private var sweepPending = false
    private var sweepAt = NEVER

    /** The number of wedges drawn, easing to a new length. */
    var slotsShown = 0f
        private set

    /** How far, in wedges, the pattern is drawn from where it is: a turn eases back to 0. */
    var rotation = 0f
        private set

    /** Where the selection marker is, in steps, easing to the chosen step; -1 without one. */
    var selectShown = -1f
        private set
    private var selectTarget = -1

    private var last = 0L
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Something changed: tick again. */
    fun wake() { wake.trySend(Unit) }

    /**
     * Hands over what the ring should show now: the values of the [count] steps (each 0..1, and
     * [on] or not), one wedge each, and the [selected] step. [key] names what is drawn (track,
     * layer, lock); when it changes, the new values sweep round.
     */
    fun retarget(key: Any, count: Int, values: FloatArray, on: BooleanArray, selected: Int) {
        val n = count.coerceIn(0, STEPS)
        val wedges = n.coerceAtLeast(1)
        val first = this.key == null
        val sameKey = key == this.key
        val encoded = FloatArray(STEPS) { i -> if (i < n && on.getOrElse(i) { false }) values.getOrElse(i) { 0f } else -1f }
        if (first) {
            for (i in 0 until STEPS) { target[i] = encoded[i].coerceAtLeast(0f); depth[i] = target[i]; active[i] = encoded[i] >= 0f }
            slotsShown = wedges.toFloat()
        } else {
            // A turned loop is drawn turned back and eased round, rather than every value morphing.
            val turn = if (sameKey && n == this.count) RingMotion.turn(previous, encoded, n) else null
            if (turn != null) {
                val turned = FloatArray(n) { i -> depth[(i - turn).mod(n)] }
                turned.copyInto(depth)
                rotation -= turn
            }
            // Only the steps both lengths share count as changed: a loop made longer or shorter
            // opens or closes its wedges, it is not a new pattern to sweep round.
            val shared = minOf(n, this.count)
            var changed = 0
            for (i in 0 until STEPS) {
                val was = active[i]
                val on2 = encoded[i] >= 0f
                if (i < shared && encoded[i] != previous[i]) changed++
                active[i] = on2
                target[i] = encoded[i].coerceAtLeast(0f)
                if (was && !on2) removed[i] = sameKey && i < n
                if (on2) removed[i] = false
            }
            if (turn == null && (!sameKey || (changed >= 3 && touchKind == null))) sweepPending = true
        }
        encoded.copyInto(previous)
        this.key = key
        this.count = n
        this.slots = wedges
        selectTarget = selected
        // It glides round from the last step chosen, but jumps from another track or layer, or
        // from a step a shorter loop no longer has.
        if (selected < 0) selectShown = -1f
        else if (selectShown < 0f || !sameKey || selected >= n || selectShown.toInt() >= n) {
            selectShown = selected.toFloat()
        }
        wake()
    }

    /** The finger landed, and the stroke it starts will do [kind]. */
    fun touch(kind: RingTouch.Stroke, radius: Float) {
        touchKind = kind; touchRadius = radius; dragging = false; strokeStep = -1; wake()
    }

    /** The finger moved to [radius] from the centre, drawing. */
    fun drag(radius: Float) {
        touchRadius = radius
        if (!dragging) dragging = true
        wake()
    }

    /** The finger lifted, or the stroke ended. */
    fun release() {
        touchKind = null; dragging = false; strokeStep = -1; wake()
    }

    /** The playhead kept under [index]: a track's, the lane's, or one of the edited track's extra heads. */
    private fun playheadAt(index: Int): Playhead = when {
        index == LANE -> lane
        index >= HEAD0 -> extra[index - HEAD0]
        else -> heads[index]
    }

    /** How strongly track [track]'s step [step] is flashing at [now], 0..1. */
    fun flash(track: Int, step: Int, now: Long): Float {
        if (hitStep[track] != step) return 0f
        return RingMotion.flash(now - hitAt[track], playheadAt(track).stepNs, hitRetrigs[track])
    }

    /** [flash] for the edited track's step [step], struck by its own playhead or any of its extra ones. */
    fun flashWithHeads(track: Int, step: Int, now: Long): Float {
        var f = flash(track, step, now)
        for (h in 0 until EXTRA_HEADS) f = maxOf(f, flash(HEAD0 + h, step, now))
        return f
    }

    /** How strongly the edited track is flashing at [now], whichever of its playheads struck. */
    fun flashWithHeads(track: Int, now: Long): Float {
        var f = flash(track, now)
        for (h in 0 until EXTRA_HEADS) f = maxOf(f, flash(HEAD0 + h, now))
        return f
    }

    /** How strongly track [track] is flashing at [now], whichever step struck. */
    fun flash(track: Int, now: Long): Float = flash(track, hitStep[track], now)

    /** The step track [track] struck last, and how long ago and how hard: for the ripple. */
    fun hitStep(track: Int): Int = hitStep[track]
    fun sinceHit(track: Int, now: Long): Long = now - hitAt[track]
    fun hitVelocity(track: Int): Float = hitVelocity[track]

    /** Where track [track]'s playhead is drawn at [now], in steps, or -1; with how visible it is, 0..1. */
    fun head(track: Int, now: Long): Float {
        if (playing) return playheadAt(track).position
        return if (now - stopAt < RingMotion.FADE_NS) fadePosition[track] else -1f
    }

    /** How visible the playheads are at [now]: whole while playing, fading once stopped. */
    fun headAlpha(now: Long): Float =
        if (playing) 1f else (1f - (now - stopAt).toFloat() / RingMotion.FADE_NS).coerceIn(0f, 1f)

    /** How far through the transport's start ping is, 0..1, or null once it has gone. */
    fun ping(): Float? {
        return if (pingRun >= 0L) pingRun.toFloat() / RingMotion.PING_NS else null
    }

    /** Whether anything is still moving, so another frame is needed. */
    var busy = false
        private set

    /** One frame at [now]: playheads and hits from the loops' clocks, then everything eases. */
    fun tick(now: Long) {
        val dt = if (last == 0L) 0L else now - last
        last = now
        val playingNow = playing
        if (playingNow && !wasPlaying) pingRun = 0L
        else if (pingRun >= 0L) {
            pingRun += dt.coerceAtMost(MAX_FRAME_NS)
            if (pingRun >= RingMotion.PING_NS) pingRun = -1L
        }
        if (!playingNow && wasPlaying) {
            stopAt = now
            lastPosition.copyInto(fadePosition)
        }
        wasPlaying = playingNow

        // The heads follow the grid; a step flashes when the sequencer says it played, at the time
        // it is heard: after its chance and condition, and late by its swing or micro-timing.
        for (t in 0 until TRACKS) {
            val clock = if (playingNow && t < counts.size) clockOf(t) else null
            heads[t].follow(clock, now)
            if (!playingNow) continue
            val hit = if (t < counts.size) hitOf(t) else null
            if (hit != null && hit.id != lastHit[t] && now >= hit.atNs) {
                lastHit[t] = hit.id
                hitAt[t] = hit.atNs; hitStep[t] = hit.step; hitVelocity[t] = hit.velocity; hitRetrigs[t] = hit.retrigs
            }
            lastPosition[t] = heads[t].position
        }
        // The edited track's extra playheads, followed and flashed as tracks are.
        for (h in 0 until EXTRA_HEADS) {
            val i = HEAD0 + h
            extra[h].follow(if (playingNow) headClockOf(h + 1) else null, now)
            if (!playingNow) continue
            val hit = headHitOf(h + 1)
            if (hit != null && hit.id != lastHit[i] && now >= hit.atNs) {
                lastHit[i] = hit.id
                hitAt[i] = hit.atNs; hitStep[i] = hit.step; hitVelocity[i] = hit.velocity; hitRetrigs[i] = hit.retrigs
            }
            lastPosition[i] = extra[h].position
        }
        if (lane.follow(if (playingNow) laneClock() else null, now) && laneLights(lane.step)) {
            hitAt[LANE] = now; hitStep[LANE] = lane.step; hitVelocity[LANE] = 1f; hitRetrigs[LANE] = 1
        }
        if (playingNow) lastPosition[LANE] = lane.position

        if (sweepPending) { sweepPending = false; sweepAt = now }
        var moving = false
        val sweeping = now - sweepAt < RingMotion.SWEEP_NS
        for (i in 0 until STEPS) {
            if (depth[i] == target[i]) continue
            // A sweep reaches each wedge in turn, clockwise from the downbeat.
            if (sweeping && slots > 0) {
                val delay = RingMotion.SWEEP_NS * (i.coerceAtMost(slots)) / slots.coerceAtLeast(1)
                if (now - sweepAt < delay) { moving = true; continue }
            }
            depth[i] = RingMotion.ease(depth[i], target[i], dt)
            if (depth[i] != target[i]) moving = true
        }
        slotsShown = RingMotion.ease(slotsShown, slots.toFloat(), dt, RingMotion.EASE_NS * 3 / 2)
        if (slotsShown != slots.toFloat()) moving = true
        if (rotation != 0f) {
            rotation = RingMotion.ease(rotation, 0f, dt, RingMotion.EASE_NS * 3 / 2)
            if (rotation != 0f) moving = true
        }
        if (selectTarget >= 0 && selectShown >= 0f && selectShown != selectTarget.toFloat()) {
            val d = RingMotion.shortest(selectShown, selectTarget.toFloat(), count.coerceAtLeast(1))
            val eased = RingMotion.ease(0f, d, dt)
            selectShown = if (eased == d) selectTarget.toFloat() else (selectShown + eased).mod(count.coerceAtLeast(1).toFloat())
            if (selectShown != selectTarget.toFloat()) moving = true
        }
        val flashing = hitAt.any { now - it < RingMotion.RIPPLE_NS }
        busy = playingNow || moving || flashing || touchKind != null || ping() != null || now - stopAt < RingMotion.FADE_NS
        frame.longValue = now
    }

    /** Ticks on every frame while [busy], and sleeps between, until the composition leaves. */
    suspend fun run() {
        while (true) {
            withFrameNanos { tick(it) }
            if (!busy) {
                wake.receive()
                last = 0L
            }
        }
    }

    companion object {
        /** Tracks, and the index a lane's hits are kept under. */
        const val TRACKS = 17
        const val LANE = TRACKS
        /** A track's extra playheads (HEADS 1–3), and where the edited track's are kept. */
        const val EXTRA_HEADS = 3
        const val HEAD0 = LANE + 1
        private const val SLOTS = HEAD0 + EXTRA_HEADS
        const val STEPS = 64
        private const val NEVER = Long.MIN_VALUE / 4
        /** The most one frame advances the ping by: two frames at 60 Hz. */
        private const val MAX_FRAME_NS = 33_000_000L
    }
}
