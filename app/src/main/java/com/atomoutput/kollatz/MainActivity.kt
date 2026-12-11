package com.atomoutput.kollatz

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import com.atomoutput.kollatz.ui.SoundDestinationPrompt
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.atomoutput.kollatz.ui.panel.PanelFrame
import com.atomoutput.kollatz.ui.SplashScreen
import com.atomoutput.kollatz.ui.rememberSplashMotion
import com.atomoutput.kollatz.ui.help.HelpOverlay
import com.atomoutput.kollatz.ui.theme.KollatzTheme
import com.atomoutput.kollatz.viewmodel.SequencerViewModel

class MainActivity : ComponentActivity() {
    companion object {
        private var splashShown = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep screen on while the app is visible — prevents auto-lock dimming
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Edge-to-edge without androidx.activity's enableEdgeToEdge(). The 1.8.2 we are held
        // to (activity 1.10 needs Compose 1.7; see the catalog) sets the bar colours through
        // Window.setStatusBarColor/setNavigationBarColor on every Android, which Android 15
        // deprecates and Play reports. The bars are hidden and the frame pads for its own
        // insets, so the colours bought nothing: what it did that matters is drawing behind
        // the bars (drawBehindSystemBars below) and turning the navigation bar's contrast
        // scrim off, done here. The status bar's scrim only ever fell on a transparent status
        // bar, which this window no longer asks for, and its setter is deprecated in 15 too.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        // Allow content to draw into display cutout (punch-hole camera) area
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        // Immersive fullscreen — hide status bar and navigation bar (but not IME/keyboard)
        drawBehindSystemBars(window)
        hideSystemBars()

        // Re-hide bars whenever the system tries to apply insets (OEM rotation workaround)
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { view, insets ->
            hideSystemBars()
            ViewCompat.onApplyWindowInsets(view, insets)
        }


        setContent {
            KollatzTheme {
                // Read before the first composition decides anything, so a user who has
                // turned animations off never sees a frame of splash rather than seeing
                // one and having it dismissed.
                val splashMotion = rememberSplashMotion()
                var showSplash by remember {
                    mutableStateOf(!splashShown && splashMotion.animated)
                }
                val viewModel: SequencerViewModel = viewModel()

                // Asked when background playback actually begins, not on the way in.
                NotificationPermissionGate(viewModel)

                AnimatedVisibility(
                    visible = showSplash,
                    exit = fadeOut(tween(splashMotion.scale(300)))
                ) {
                    SplashScreen(splashMotion) { splashShown = true; showSplash = false }
                }

                AnimatedVisibility(
                    visible = !showSplash,
                    enter = fadeIn(tween(300))
                ) {
                    val showHelp by viewModel.showHelp.collectAsState()

                    // UX-009. One inset policy for the whole app, applied here rather than
                    // per screen. Fullscreen is unchanged: the bars stay hidden. This only
                    // decides where content may land when they are not.
                    //
                    // systemBars is the safety net. Hidden bars report zero insets, so on a
                    // device that honours the hide this costs nothing; on the Samsung and
                    // Honor handsets in docs/IMMERSIVE_MODE_FIX.md, which drew content
                    // behind the navigation bar, it is the difference. displayCutout is taken
                    // on the horizontal edges only, to keep keys out from under a side notch.
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .windowInsetsPadding(
                                WindowInsets.systemBars.union(
                                    WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                                )
                            )
                    ) {
                        // The fixed frame is the whole interface: see docs/redesign-2026-11-14.
                        // Help is the one screen drawn over it.
                        if (showHelp) {
                            val mode by viewModel.panel.mode.collectAsState()
                            HelpOverlay(mode = mode, onDismiss = { viewModel.closeHelp() })
                        } else {
                            PanelFrame(viewModel)
                        }
                        SoundDestinationPrompt(viewModel)
                    }
                }
            }
        }

        // Post hide after view tree is fully laid out (OEM timing workaround)
        window.decorView.post { hideSystemBars() }
    }

    private fun hideSystemBars() {
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
        insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemBars()
    }

}

/**
 * Asks for notification permission when background playback starts, and not before.
 *
 * UX-011: this used to run in `onCreate`, so a permission dialog was the first thing a new
 * user met — before any sound, and with no way on screen to find out what notifications had
 * to do with a MIDI sequencer.
 *
 * Playback itself does not depend on the permission. The foreground service runs either
 * way; what a refusal costs is the transport control in the notification shade, which is
 * why a refusal is explained rather than repeated, and why nothing here blocks anything.
 */
@Composable
private fun NotificationPermissionGate(viewModel: SequencerViewModel) {
    // POST_NOTIFICATIONS does not exist below 33 — it is granted by installing. The policy
    // states this too and is what the tests assert; the guard is repeated here so that
    // every reference to the constant below sits inside a version check that lint can see,
    // and so nothing on an older device builds a launcher it can never use.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

    val activity = LocalContext.current as? Activity ?: return
    val isPlaying by viewModel.isPlaying.collectAsState()

    // Per process, deliberately. Refusals across launches are Android's to remember: after
    // the second it stops showing the prompt at all, and asking again is then a no-op
    // rather than a nag.
    var askedThisSession by rememberSaveable { mutableStateOf(false) }
    var explaining by rememberSaveable { mutableStateOf(false) }

    val deniedMessage = stringResource(R.string.notification_permission_denied)
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) viewModel.showStatus(deniedMessage)
    }

    fun request() {
        askedThisSession = true
        launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    LaunchedEffect(isPlaying, askedThisSession) {
        if (!isPlaying) return@LaunchedEffect

        val granted = ContextCompat.checkSelfPermission(
            activity, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

        val rationale = ActivityCompat.shouldShowRequestPermissionRationale(
            activity, Manifest.permission.POST_NOTIFICATIONS
        )

        when (
            NotificationPermissionPolicy.next(
                granted = granted,
                backgroundPlaybackStarting = true,
                askedThisSession = askedThisSession,
                systemSuggestsRationale = rationale
            )
        ) {
            NotificationPermissionStep.NONE -> Unit
            NotificationPermissionStep.ASK -> request()
            NotificationPermissionStep.EXPLAIN_FIRST -> explaining = true
        }
    }

    if (explaining) {
        // Drawn like the frame it opens over: black, a hairline, square corners, Inter.
        val panel = com.atomoutput.kollatz.ui.panel.Panel
        AlertDialog(
            onDismissRequest = { explaining = false; askedThisSession = true },
            modifier = Modifier.border(1.dp, panel.Hairline, androidx.compose.ui.graphics.RectangleShape),
            shape = androidx.compose.ui.graphics.RectangleShape,
            containerColor = panel.Ground,
            title = { Text(stringResource(R.string.notification_permission_title), style = panel.Number) },
            text = { Text(stringResource(R.string.notification_permission_rationale), style = panel.Word) },
            confirmButton = {
                TextButton(onClick = { explaining = false; request() }) {
                    Text(stringResource(R.string.notification_permission_allow), style = panel.Word.copy(color = panel.Ink))
                }
            },
            dismissButton = {
                TextButton(onClick = { explaining = false; askedThisSession = true }) {
                    Text(stringResource(R.string.notification_permission_not_now), style = panel.Word.copy(color = panel.Secondary))
                }
            }
        )
    }
}

/**
 * Lay the window out behind the system bars. From Android 15 a window targeting 35+ always
 * does, and Window.setDecorFitsSystemWindows, which WindowCompat calls, is deprecated there;
 * so it is only asked for below 15.
 */
fun drawBehindSystemBars(window: android.view.Window) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
    }
}
