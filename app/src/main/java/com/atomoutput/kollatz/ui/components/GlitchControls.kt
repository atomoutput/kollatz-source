package com.atomoutput.kollatz.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

// ==================== IMMERSIVE MODE ====================

/** Apply immersive mode to a Dialog/AlertDialog window so system bars stay hidden. */
@Composable
fun DialogImmersiveMode() {
    val view = LocalView.current
    DisposableEffect(Unit) {
        val dialogWindow = (view.parent as? DialogWindowProvider)?.window
            ?: return@DisposableEffect onDispose {}
        applyImmersiveToWindow(dialogWindow, clearFocusable = true)
        onDispose {}
    }
}

/** Variant for dialogs with keyboard input — does not set FLAG_NOT_FOCUSABLE. */
@Composable
fun DialogImmersiveModeWithKeyboard() {
    val view = LocalView.current
    DisposableEffect(Unit) {
        val dialogWindow = (view.parent as? DialogWindowProvider)?.window
            ?: return@DisposableEffect onDispose {}
        applyImmersiveToWindow(dialogWindow, clearFocusable = false)
        onDispose {}
    }
}

/** Re-hide bars on the Activity window for Popup/DropdownMenu (no DialogWindowProvider). */
@Suppress("DEPRECATION")
@Composable
fun PopupImmersiveMode() {
    val view = LocalView.current
    DisposableEffect(Unit) {
        val activity = view.context as? android.app.Activity
            ?: return@DisposableEffect onDispose {}
        val w = activity.window
        hideImmersive(w)
        onDispose { hideImmersive(w) }
    }
}

private fun hideImmersive(window: android.view.Window) {
    val controller = WindowInsetsControllerCompat(window, window.decorView)
    controller.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
    controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
}

private fun applyImmersiveToWindow(window: android.view.Window, clearFocusable: Boolean) {
    com.atomoutput.kollatz.drawBehindSystemBars(window)
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
        window.attributes.layoutInDisplayCutoutMode =
            android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
        @Suppress("DEPRECATION")
        window.attributes.layoutInDisplayCutoutMode =
            android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
    if (clearFocusable) {
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        )
    }
    hideImmersive(window)
    if (clearFocusable) {
        window.decorView.post {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
    }
}


/**
 * The one tappable control the dialogs over the frame use, drawn as the frame draws a key: a
 * word, a hairline box, and a filled field while it is on.
 *
 * UX-002: [kind] is what an accessibility service is told this is. It defaults to
 * [ControlKind.Action], because claiming to be a switch that never switches is a worse lie than
 * claiming nothing. See [ControlKind] for why the other two are worth spelling out. [fill] is the
 * colour of the field while [isActive]; red for a key that overwrites something.
 */
@Composable
fun PanelButton(
    label: String,
    isActive: Boolean,
    modifier: Modifier = Modifier,
    kind: ControlKind = ControlKind.Action,
    fill: Color = com.atomoutput.kollatz.ui.panel.Panel.Ink,
    content: (@Composable (Color) -> Unit)? = null,
    onClick: () -> Unit
) {
    val panel = com.atomoutput.kollatz.ui.panel.Panel
    val foreground = if (isActive) panel.Ground else panel.Ink
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp, minWidth = 48.dp)
            .background(if (isActive) fill else panel.Ground, RectangleShape)
            .border(1.dp, if (isActive) fill else panel.Hairline, RectangleShape)
            .controlSemantics(
                kind = kind,
                active = isActive,
                // A content slot replaces the label rather than joining it, so when one is
                // supplied the label is the only name this control has.
                label = label.takeIf { content != null && it.isNotBlank() },
                onClick = onClick
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        if (content != null) content(foreground)
        else Text(text = label, style = panel.Word.copy(color = foreground), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
