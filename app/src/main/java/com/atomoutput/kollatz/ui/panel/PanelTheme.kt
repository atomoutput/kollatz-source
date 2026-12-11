package com.atomoutput.kollatz.ui.panel

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import com.atomoutput.kollatz.R

/**
 * The frame's whole visual vocabulary. Nothing under `ui/panel/` names a colour, a font or a
 * corner anywhere else.
 *
 * Grey is structure, white is selection, a hue is a track, red is clipping and destruction.
 * No gradients, glows or rounded corners. Transparency is for what moves (a flash fading, the
 * playhead's stepped trail: see [RingMotion]) and for what is faint by meaning (an inherited
 * value), never decoration on a still picture.
 */
object Panel {
    val Ground = Color(0xFF000000)
    val Ink = Color(0xFFFFFFFF)
    val Secondary = Color(0xFF8A8A8A)
    val Hairline = Color(0xFF3A3A3A)
    val Signal = Color(0xFFFF2A00)

    /**
     * One flat hue per track, 45° apart round the wheel, starting at orange as the wireframe
     * did. Lightness alternates between two levels (OKLab 0.84 and 0.72): with one lightness
     * for all eight, tracks 05, 06 and 07 were a single colour under deuteranopia. With two,
     * the closest pair under any of the three common deficiencies is 4.5 ΔE OK, against 0.3
     * before. See docs/redesign-2026-11-14/AUDIT.md, section 4.
     */
    val Tracks: List<Color> = listOf(
        Color(0xFFE78A45), Color(0xFFE0CC55), Color(0xFF67BB6B), Color(0xFF26E7DF),
        Color(0xFF2EB1EF), Color(0xFFC0C5FF), Color(0xFFD084D5), Color(0xFFFFB2BD)
    )

    /** Tracks 9–16 repeat the eight hues; their numbers and positions tell them apart. */
    fun track(index: Int): Color = Tracks[index.mod(Tracks.size)]

    /** Text follows the system's font scale this far and stops: the frame cannot grow. */
    const val MAX_FONT_SCALE = 1.15f

    @OptIn(ExperimentalTextApi::class)
    private fun inter(weight: Int) = Font(
        R.font.inter_variable, FontWeight(weight),
        variationSettings = FontVariation.Settings(FontVariation.weight(weight))
    )

    val Inter = FontFamily(inter(300), inter(400), inter(600))

    /** Tabular figures, so a number does not shift sideways as it changes. */
    private const val TABULAR = "tnum"

    /** A value in a cell. */
    val Number = TextStyle(fontFamily = Inter, fontWeight = FontWeight(300), fontSize = 18.sp, fontFeatureSettings = TABULAR, color = Ink)

    /** A value with room: the tempo, the track in the centre of the ring. */
    val Large = TextStyle(fontFamily = Inter, fontWeight = FontWeight(300), fontSize = 28.sp, fontFeatureSettings = TABULAR, color = Ink)

    /** A navigation key's word. */
    val Word = TextStyle(fontFamily = Inter, fontWeight = FontWeight(400), fontSize = 13.sp, color = Secondary)

    /** A legend label, a ring word. The smallest text the frame draws: the app's 12 sp floor. */
    val Small = TextStyle(fontFamily = Inter, fontWeight = FontWeight(400), fontSize = 12.sp, fontFeatureSettings = TABULAR, color = Secondary)
}

/** Caps the font scale for everything inside: see [Panel.MAX_FONT_SCALE]. */
@Composable
fun PanelTextScale(content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val capped = Density(density.density, density.fontScale.coerceAtMost(Panel.MAX_FONT_SCALE))
    CompositionLocalProvider(LocalDensity provides capped, content = content)
}
