package com.atomoutput.kollatz.ui.panel

/**
 * Where every row of the frame goes, for a window of a given size, in dp.
 *
 * Every row has a fixed height except the display, which is a square that takes what is left,
 * up to the full width. So the frame fits any window without scaling its text or its targets:
 * a shorter screen gets a smaller picture, never smaller keys. A taller one, once the display is
 * as wide as the window and the bank as tall as it grows, gets room around the display, so the
 * frame still fills it rather than leaving a band under the mode keys.
 *
 * Landscape is the same rows with the display on the left, and the display is what the width is
 * spent on: the column beside it is kept to the narrowest that holds eight page keys, [COLUMN_MIN].
 * A window tall enough gives the modes a row of their own under the tracks, as portrait does, and
 * lets the bank grow into the height. A phone on its side is not: there the modes run down the left
 * edge as a rail, [RAIL] wide, the depth of their row in portrait. They used to share the page keys'
 * row, which made the column twelve keys wide and left the ring a third of the screen.
 * Whichever arrangement gives the larger display is used, portrait included.
 *
 * On a large screen the whole frame is drawn larger rather than leaving phone-sized keys in a sea of
 * space: see [scaleFor].
 */
object FrameLayout {
    const val TRANSPORT = 52f
    const val READOUT = 48f
    const val BANK_ROW = 73f
    const val KEYS = 48f
    const val MODES = 56f
    const val GAP = 4f
    const val MARGIN = 8f

    /** The smallest a touch target may be. */
    const val KEY = 48f

    /** A bank row grows into spare height up to this, so slack is not left as a blank band. */
    const val BANK_ROW_MAX = 92f

    /** The most pages any mode has: pattern's eight. FrameRulesTest holds every mode to it. */
    const val MAX_PAGES = 8

    /** Pattern, sound, mix and play. */
    const val MODE_KEYS = 4

    /** The narrowest the right column is in landscape: eight page keys of [KEY], inside the margins. */
    const val COLUMN_MIN = MAX_PAGES * KEY + 2 * (MARGIN - 2)

    /** The modes' rail down the left edge in landscape: as wide as their row is deep in portrait. */
    const val RAIL = MODES

    /**
     * The widest the landscape column grows, as a share of the ring beside it. Past this, width the
     * ring cannot use (it is already as tall as the window) is left around the ring rather than
     * stretching the keys, so on a 21:9 phone the two halves stay even.
     */
    const val COLUMN_SHARE = 1.1f

    /** How tall a bank row may grow in a landscape window tall enough for the modes' own row. */
    const val BANK_ROW_TALL = 140f

    /** The short side, in dp, past which the frame is drawn larger; and the most it is scaled. */
    const val SCALE_FROM = 600f
    const val MAX_SCALE = 1.35f

    /** Rows stacked in portrait, besides the display: transport, readout, bank, pages, tracks, modes. */
    private const val PORTRAIT_FIXED = TRANSPORT + READOUT + 2 * BANK_ROW + KEYS + KEYS + MODES + 6 * GAP

    /**
     * Rows in the landscape column with the modes on the rail: transport, readout, bank, pages,
     * tracks. The least height the landscape frame works in: 360 dp, a common phone on its side.
     */
    const val LANDSCAPE_FIXED = TRANSPORT + READOUT + 2 * BANK_ROW + KEYS + KEYS + 4 * GAP

    /** The same with the modes on a row of their own below the tracks. */
    const val LANDSCAPE_SPLIT_FIXED = LANDSCAPE_FIXED + MODES + GAP

    data class Geometry(
        val landscape: Boolean,
        /** Side of the display square. Zero when the window has no room for one. */
        val display: Float,
        /** Height of one bank row. */
        val bankRow: Float,
        /** Width of the column the bank and keys sit in: the window in portrait, the right side in landscape. */
        val column: Float,
        /** Height the frame takes; never more than the window. */
        val height: Float,
        /** In landscape, whether the modes have a row of their own under the tracks. */
        val splitKeys: Boolean = false,
        /** In landscape, whether the modes run down the left edge, [RAIL] wide, beside the display. */
        val rail: Boolean = false,
        /**
         * The space the ring is centred in, at least [display]: in landscape its width, in portrait
         * its height.
         */
        val stage: Float = display
    )

    /**
     * How much larger than its dp sizes the frame is drawn in a window [width] × [height] dp: 1 up
     * to a short side of [SCALE_FROM], then in proportion, up to [MAX_SCALE]. A phone is never
     * scaled; a 10-inch tablet gets about a third larger keys, text and cells, and the frame is laid
     * out for the window divided by this, so it still fills it.
     */
    fun scaleFor(width: Float, height: Float): Float = (minOf(width, height) / SCALE_FROM).coerceIn(1f, MAX_SCALE)

    fun of(width: Float, height: Float): Geometry {
        val portraitDisplay = minOf(width, height - PORTRAIT_FIXED).coerceAtLeast(0f)
        val landscape = landscape(width, height)

        return if (landscape != null && landscape.display > portraitDisplay) landscape else {
            val spare = height - PORTRAIT_FIXED - portraitDisplay
            val row = BANK_ROW + (spare / 2).coerceIn(0f, BANK_ROW_MAX - BANK_ROW)
            // What the bank cannot take goes around the ring, which is already the window's width.
            val stage = portraitDisplay + (spare - 2 * (row - BANK_ROW)).coerceAtLeast(0f)
            Geometry(false, portraitDisplay, row, width, minOf(height, PORTRAIT_FIXED + stage + 2 * (row - BANK_ROW)), stage = stage)
        }
    }

    /**
     * The landscape frame for [width] × [height], or null when the window is too short for its
     * column. The modes take a row only where the height allows it, since that costs no width; the
     * rail costs [RAIL] of width and nothing else. Width the display cannot use, being as tall as
     * the window, goes to the column, up to [COLUMN_SHARE] of the ring, and then around the ring.
     */
    private fun landscape(width: Float, height: Float): Geometry? {
        if (height < LANDSCAPE_FIXED) return null
        val split = height >= LANDSCAPE_SPLIT_FIXED
        val fixed = if (split) LANDSCAPE_SPLIT_FIXED else LANDSCAPE_FIXED
        val rail = if (split) 0f else RAIL
        val display = minOf(height, width - rail - COLUMN_MIN).coerceAtLeast(0f)
        val column = (width - rail - display).coerceAtMost(maxOf(COLUMN_MIN, display * COLUMN_SHARE))
        val spare = height - fixed
        val row = BANK_ROW + (spare / 2).coerceIn(0f, (if (split) BANK_ROW_TALL else BANK_ROW_MAX) - BANK_ROW)
        return Geometry(true, display, row, column, height, splitKeys = split, rail = !split,
            stage = width - rail - column)
    }
}
