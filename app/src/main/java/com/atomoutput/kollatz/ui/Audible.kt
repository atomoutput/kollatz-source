package com.atomoutput.kollatz.ui

/** Whether a track can be heard: not muted, and soloed when anything is. */
internal fun audible(muted: List<Boolean>, soloed: List<Boolean>, track: Int): Boolean {
    if (muted.getOrElse(track) { false }) return false
    return soloed.none { it } || soloed.getOrElse(track) { false }
}
