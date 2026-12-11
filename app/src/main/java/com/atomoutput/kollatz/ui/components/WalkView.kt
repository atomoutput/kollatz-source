package com.atomoutput.kollatz.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.audio.AudioEngine
import com.atomoutput.kollatz.audio.PartPicture
import com.atomoutput.kollatz.audio.WalkPicture
import com.atomoutput.kollatz.data.InternalPart

/**
 * A part's picture: live from the engine while one is running and publishing, otherwise derived
 * from the patch so the shape is on screen before a note has been played.
 *
 * Watching is scoped to this composable — the engine publishes nothing when the panel is not on
 * screen — and the poll runs on frame ticks, so it stops with the screen. A publish is at most
 * thirty a second; a frame that finds nothing new changes nothing.
 */
@Composable
fun rememberPartPicture(channel: Int, part: InternalPart): State<PartPicture> {
    val offline = remember(part.walk, part.amp, part.mod) { PartPicture.offline(part) }
    val offlineState = rememberUpdatedState(offline)
    val live = remember(channel) { mutableStateOf<PartPicture?>(null) }

    DisposableEffect(channel) {
        AudioEngine.watchPart(channel)
        onDispose { AudioEngine.watchPart(-1) }
    }
    LaunchedEffect(channel) {
        // No library, no pictures: the patch's own shape is all there is, and a frame loop that
        // can never read anything would only keep the UI from ever going idle.
        if (!AudioEngine.available) return@LaunchedEffect
        val buffer = FloatArray(PartPicture.FLOATS)
        var lastSeq = 0
        var lastFresh = 0L
        while (true) {
            val now = withFrameNanos { it }
            val seq = AudioEngine.snapshot(buffer)
            if (seq != 0 && seq != lastSeq) {
                lastSeq = seq
                lastFresh = now
                live.value = PartPicture.parse(buffer)
            } else if (live.value != null && now - lastFresh > STALE_NS) {
                // The stream closed or stopped publishing: fall back to the patch's own shape.
                live.value = null
            }
        }
    }
    return remember(channel) { derivedStateOf { live.value ?: offlineState.value } }
}

/**
 * The watched part's latest output, [AudioEngine.TRACE_FRAMES] samples oldest first, or null when
 * the engine is not publishing one. Polled on frame ticks like [rememberPartPicture], which is what
 * asks the engine to watch [channel]; the two are published together.
 */
@Composable
fun rememberPartTrace(channel: Int): State<FloatArray?> {
    val trace = remember(channel) { mutableStateOf<FloatArray?>(null) }
    LaunchedEffect(channel) {
        if (!AudioEngine.available) return@LaunchedEffect
        val buffer = FloatArray(AudioEngine.TRACE_FRAMES)
        var lastSeq = 0
        var lastFresh = 0L
        while (true) {
            val now = withFrameNanos { it }
            val seq = AudioEngine.trace(buffer)
            if (seq != 0 && seq != lastSeq) {
                lastSeq = seq
                lastFresh = now
                trace.value = buffer.copyOf()
            } else if (trace.value != null && now - lastFresh > STALE_NS) {
                trace.value = null
            }
        }
    }
    return trace
}

private const val STALE_NS = 500_000_000L
