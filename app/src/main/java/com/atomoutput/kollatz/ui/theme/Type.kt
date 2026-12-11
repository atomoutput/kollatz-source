package com.atomoutput.kollatz.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * The sizes text is allowed to be.
 *
 * UX-001: 427 of the app's 439 `fontSize` declarations were below 12sp — 130 at 9sp, 122 at
 * 8sp, 75 at 7sp, one at 5sp — and the theme defined three styles that almost nothing used.
 * Small monospaced type looks precise in a mockup and is not readable on a high-density
 * phone at arm's length, in a dark room, on a stage, or with anything less than good vision.
 *
 * These are the tiers, not a continuum. Every size in the app resolves to one of them, so
 * "make the labels one point bigger" is one edit rather than four hundred, and a new screen
 * cannot quietly introduce a 7sp label.
 *
 * [Caption] is the floor. The review asks for approximately 12sp as the lower bound for
 * anything meant to be read, and validated rather than mechanically enforced — 12sp is what
 * validated here on a 411dp-wide device with a 16-step grid, which is the tightest layout
 * the app has.
 */
object TypeScale {
    /** The smallest text that still has to be read: units, timestamps, secondary marks. */
    val Caption = 12.sp

    /** Control labels and their values — most of an instrument's surface. */
    val Label = 13.sp

    /** Explanatory copy, and the headings inside a panel. */
    val Body = 14.sp

    /** Panel and section titles. */
    val Title = 16.sp

    /** Screen titles. */
    val Screen = 20.sp

    /** Nothing meant to be read may be smaller than this. */
    val Floor = Caption
}

val Typography = Typography(
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Bold,
        fontSize = TypeScale.Label
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Bold,
        fontSize = TypeScale.Screen
    )
)
