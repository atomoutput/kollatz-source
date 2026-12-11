package com.atomoutput.kollatz

import android.os.Build

/** What to do about POST_NOTIFICATIONS at a given moment. */
enum class NotificationPermissionStep {
    /** Nothing to ask for, or nothing to ask for yet. */
    NONE,

    /** Say what the permission buys before the system prompt, because it was refused before. */
    EXPLAIN_FIRST,

    /** Show the system prompt. */
    ASK
}

/**
 * When to ask for notification permission.
 *
 * UX-011: it used to be asked for in `onCreate`, before the user had started playback, seen
 * a sequencer, or had any way to know what notifications had to do with a MIDI app. A
 * permission dialog is the first thing a new user met, and the honest answer to "why?" was
 * not available anywhere on screen.
 *
 * The permission is what makes the foreground service's notification visible. Playback does
 * not depend on it — the service still runs when it is refused — so what is actually lost is
 * the transport control in the shade. That is worth asking for at the moment it becomes
 * true, which is when playback starts, and worth nothing at all before then.
 */
object NotificationPermissionPolicy {

    /**
     * The step to take, given where the app and the user are.
     *
     * [backgroundPlaybackStarting] is the whole point: every other condition here was
     * already satisfied at launch, and the missing one was context.
     *
     * [askedThisSession] stops the same run from asking twice — the flow is driven by
     * playback starting, and a user may start playback many times. Refusals across launches
     * are Android's own to remember; after two it stops showing the prompt at all, which is
     * why nothing is persisted here.
     */
    fun next(
        sdkInt: Int = Build.VERSION.SDK_INT,
        granted: Boolean,
        backgroundPlaybackStarting: Boolean,
        askedThisSession: Boolean,
        systemSuggestsRationale: Boolean
    ): NotificationPermissionStep = when {
        // The permission did not exist before 33; it is granted by installing.
        sdkInt < Build.VERSION_CODES.TIRAMISU -> NotificationPermissionStep.NONE
        granted -> NotificationPermissionStep.NONE
        !backgroundPlaybackStarting -> NotificationPermissionStep.NONE
        askedThisSession -> NotificationPermissionStep.NONE
        systemSuggestsRationale -> NotificationPermissionStep.EXPLAIN_FIRST
        else -> NotificationPermissionStep.ASK
    }
}
