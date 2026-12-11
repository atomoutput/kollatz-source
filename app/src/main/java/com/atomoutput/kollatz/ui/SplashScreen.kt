package com.atomoutput.kollatz.ui

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.ui.panel.Panel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.random.Random
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role

/**
 * The motion budget the system settings allow, read once.
 *
 * `ANIMATOR_DURATION_SCALE` is what Android's "Remove animations" accessibility setting
 * writes to, and it is the only reduced-motion signal available on the minimum SDK here.
 */
@Composable
fun rememberSplashMotion(): SplashMotion {
    val context = LocalContext.current
    return remember(context) {
        val scale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
        SplashMotion.forAnimationScale(scale)
    }
}

/**
 * Ikeda-inspired animated splash screen.
 * Dense thin lines, monochromatic white-on-black.
 *
 * Discrete flicker is retaken no more often than [SplashMotion.flashIntervalMs]; continuous
 * motion still runs per frame. Tapping anywhere ends it, and when the user has asked for no
 * animations it never runs at all.
 */
@Composable
fun SplashScreen(motion: SplashMotion = rememberSplashMotion(), onFinished: () -> Unit) {
    val finish by rememberUpdatedState(onFinished)

    // Nothing to show, and nothing worth holding the app closed for.
    if (!motion.animated) {
        LaunchedEffect(Unit) { finish() }
        return
    }
    val matrixBoot = remember { Animatable(0f) }
    val spikesRise = remember { Animatable(0f) }
    val glitchPhase = remember { Animatable(0f) }
    val fadeOut = remember { Animatable(1f) }

    // Which flash bucket we are in. This used to be the raw frame time, which meant a new
    // random seed — and so a new set of dropouts — roughly thirty times a second, and a
    // recomposition on every frame of startup to carry it. It now advances at the flash
    // floor, so the state changes about three times a second and the continuous animations
    // below are what move in between.
    var flashTick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(motion) {
        while (true) {
            withFrameMillis { frameMs ->
                val bucket = frameMs / motion.flashIntervalMs
                if (bucket != flashTick) flashTick = bucket
            }
        }
    }

    LaunchedEffect(motion) {
        launch { matrixBoot.animateTo(1f, tween(motion.scale(400), easing = LinearEasing)) }
        delay(motion.scale(150).toLong())
        launch { spikesRise.animateTo(1f, tween(motion.scale(500), easing = FastOutSlowInEasing)) }
        delay(motion.scale(550).toLong())
        launch { glitchPhase.animateTo(1f, tween(motion.scale(500), easing = LinearEasing)) }
        delay(motion.scale(600).toLong())
        fadeOut.animateTo(0f, tween(motion.scale(300), easing = LinearEasing))
        finish()
    }

    val rng = remember { Random(42) }

    // Dense barcode rows — 30+ thin lines spread across the screen
    data class Seg(val x: Float, val w: Float, val a: Float)
    data class Row(val y: Float, val h: Float, val segs: List<Seg>)

    val rows = remember {
        val list = mutableListOf<Row>()
        // Generate 35 rows spread across 10%-90% of height
        for (i in 0 until 35) {
            val y = 0.10f + (i / 35f) * 0.80f + (rng.nextFloat() - 0.5f) * 0.01f
            val thickness = rng.nextFloat() * 0.0015f + 0.0008f // very thin: 0.08%-0.23% of height
            val segs = mutableListOf<Seg>()
            var x = rng.nextFloat() * 0.12f + 0.05f
            while (x < 0.95f) {
                val sw = rng.nextFloat() * 0.08f + 0.01f
                val sa = rng.nextFloat() * 0.8f + 0.15f
                segs.add(Seg(x, sw.coerceAtMost(0.95f - x), sa))
                x += sw + rng.nextFloat() * 0.02f + 0.005f
            }
            list.add(Row(y, thickness, segs))
        }
        list
    }

    // Vertical spike data — more spikes, thinner
    data class Spike(val x: Float, val w: Float, val maxH: Float, val a: Float, val delay: Float)
    val spikes = remember {
        listOf(
            Spike(0.25f, 0.005f, 0.20f, 0.6f, 0.0f),
            Spike(0.33f, 0.004f, 0.30f, 0.7f, 0.05f),
            Spike(0.38f, 0.006f, 0.40f, 0.85f, 0.0f),
            Spike(0.44f, 0.003f, 0.15f, 0.5f, 0.15f),
            Spike(0.48f, 0.005f, 0.22f, 0.6f, 0.1f),
            Spike(0.55f, 0.008f, 0.55f, 0.75f, 0.08f),
            Spike(0.62f, 0.004f, 0.18f, 0.55f, 0.2f),
            Spike(0.68f, 0.006f, 0.35f, 0.65f, 0.12f),
            Spike(0.75f, 0.003f, 0.12f, 0.45f, 0.25f),
        )
    }

    // Glitch fragments — more of them, smaller
    data class Frag(val x: Float, val y: Float, val w: Float, val h: Float)
    val frags = remember {
        (0 until 25).map {
            Frag(
                x = rng.nextFloat() * 0.85f + 0.05f,
                y = rng.nextFloat() * 0.85f + 0.05f,
                w = rng.nextFloat() * 0.025f + 0.003f,
                h = rng.nextFloat() * 0.003f + 0.0008f
            )
        }
    }

    val skipLabel = stringResource(R.string.splash_skip)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            // The splash is decoration, so it must never be something to sit through.
            // No ripple: an indication on a full-screen surface is its own flash.
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { finish() }
            .semantics {
                contentDescription = skipLabel
                role = Role.Button
                onClick(label = skipLabel, action = { finish(); true })
            }
    ) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val cw = size.width
        val ch = size.height
        val master = fadeOut.value

        val boot = matrixBoot.value
        val spikeP = spikesRise.value
        val glitch = glitchPhase.value

        // One seed per flash bucket rather than per frame, so every discrete decision
        // below — blanking a row, dropping a segment, switching a fragment on — is
        // retaken at the flash floor instead of at the display's refresh rate.
        val jRng = Random(flashTick)

        // ── Barcode rows ──
        if (boot > 0f) {
            rows.forEachIndexed { i, row ->
                val stagger = i.toFloat() / rows.size
                val progress = ((boot - stagger * 0.5f) / 0.5f).coerceIn(0f, 1f)
                if (progress <= 0f) return@forEachIndexed

                // Per-row jitter: occasionally blank entire row
                if (jRng.nextFloat() < 0.08f) return@forEachIndexed

                // Per-row Y jitter (1-2 pixels of vertical shake)
                val yJitter = (jRng.nextFloat() - 0.5f) * 0.004f

                for (seg in row.segs) {
                    // Aggressive per-segment flicker
                    val flicker = when {
                        jRng.nextFloat() < 0.12f -> 0f      // dropout
                        jRng.nextFloat() < 0.25f -> 0.15f   // dim
                        else -> 1f
                    }

                    val alpha = (seg.a * progress * flicker).coerceIn(0f, 1f) * master

                    if (alpha > 0.01f) {
                        drawRect(
                            color = Color.White,
                            topLeft = Offset(seg.x * cw, (row.y + yJitter) * ch),
                            size = Size(seg.w * cw, row.h * ch),
                            alpha = alpha
                        )
                    }
                }
            }
        }

        // ── Vertical spikes ──
        if (spikeP > 0f) {
            val centerY = ch * 0.48f
            for (spike in spikes) {
                val sp = ((spikeP - spike.delay) / (1f - spike.delay)).coerceIn(0f, 1f)
                if (sp <= 0f) continue

                val sH = spike.maxH * ch * sp
                // Spike jitter: slight x wobble
                val xJitter = (jRng.nextFloat() - 0.5f) * 0.003f
                val alphaJitter = if (jRng.nextFloat() < 0.1f) 0.3f else 1f

                drawRect(
                    color = Color.White,
                    topLeft = Offset((spike.x + xJitter) * cw, centerY - sH / 2),
                    size = Size(spike.w * cw, sH),
                    alpha = spike.a * alphaJitter * master
                )
                // Hair-thin shadow
                drawRect(
                    color = Color.White,
                    topLeft = Offset((spike.x + xJitter) * cw + spike.w * cw, centerY - sH / 2),
                    size = Size(cw * 0.0015f, sH),
                    alpha = spike.a * 0.2f * alphaJitter * master
                )
            }
        }

        // ── Glitch fragments ──
        if (glitch > 0f) {
            for (frag in frags) {
                // Rapid on/off — more aggressive than before
                val on = jRng.nextFloat() < (0.2f + glitch * 0.6f)
                if (!on) continue
                val fa = (glitch * (0.3f + jRng.nextFloat() * 0.7f)).coerceIn(0f, 1f) * master
                drawRect(Color.White, Offset(frag.x * cw, frag.y * ch), Size(frag.w * cw, frag.h * ch), alpha = fa)
            }

            // Brackets (top-left)
            val ba = (glitch * 0.7f).coerceIn(0f, 0.7f) * master
            drawRect(Color.White, Offset(cw * 0.10f, ch * 0.12f), Size(cw * 0.05f, ch * 0.0015f), alpha = ba)
            drawRect(Color.White, Offset(cw * 0.10f, ch * 0.122f), Size(cw * 0.025f, ch * 0.0015f), alpha = ba * 0.5f)
            // Brackets (bottom-right)
            drawRect(Color.White, Offset(cw * 0.82f, ch * 0.86f), Size(cw * 0.05f, ch * 0.0015f), alpha = ba * 0.4f)
            drawRect(Color.White, Offset(cw * 0.845f, ch * 0.858f), Size(cw * 0.025f, ch * 0.0015f), alpha = ba * 0.3f)

            // 4-2-1 collapse — thin vertical lines
            val ca = (glitch * 0.8f).coerceIn(0f, 0.8f) * master
            drawRect(Color.White, Offset(cw * 0.70f, ch * 0.60f), Size(cw * 0.005f, ch * 0.14f), alpha = ca)
            drawRect(Color.White, Offset(cw * 0.74f, ch * 0.65f), Size(cw * 0.004f, ch * 0.07f), alpha = ca * 0.6f)
            drawRect(Color.White, Offset(cw * 0.78f, ch * 0.68f), Size(cw * 0.003f, ch * 0.035f), alpha = ca * 0.35f)
        }

        // ── Faint edge lines ──
        if (boot > 0.15f) {
            val ea = 0.06f * master
            drawRect(Color.White, Offset(cw * 0.04f, ch * 0.04f), Size(cw * 0.80f, ch * 0.001f), alpha = ea)
            drawRect(Color.White, Offset(cw * 0.15f, ch * 0.08f), Size(cw * 0.30f, ch * 0.001f), alpha = ea * 0.7f)
            drawRect(Color.White, Offset(cw * 0.60f, ch * 0.93f), Size(cw * 0.20f, ch * 0.001f), alpha = ea)
            drawRect(Color.White, Offset(cw * 0.03f, ch * 0.96f), Size(cw * 0.85f, ch * 0.001f), alpha = ea * 0.5f)
        }
    }

        // The product mark. The review's note that the splash carries no product mark and
        // no loading value is what makes two seconds of it hard to justify; the name is
        // the one thing on screen that says which app opened. It rides the spike phase in
        // and the master fade out, both continuous, so it never contributes a flash.
        Text(
            text = stringResource(R.string.app_name).uppercase(),
            color = Color.White,
            fontFamily = Panel.Inter,
            fontWeight = FontWeight.Light,
            fontSize = 14.sp,
            letterSpacing = 8.sp,
            modifier = Modifier
                .align(Alignment.Center)
                .alpha(spikesRise.value * fadeOut.value)
        )
    }
}
