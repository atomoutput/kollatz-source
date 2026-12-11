package com.atomoutput.kollatz.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.atomoutput.kollatz.ui.panel.Panel

/**
 * The few Material pieces left over the frame (the ⋮ menu, a text field's cursor) take the frame's
 * colours: white on black, grey for structure. A menu sits on a near-black so it reads as lifted
 * off the frame without a second palette.
 */
private val DarkColorScheme = darkColorScheme(
    primary = Panel.Ink,
    secondary = Panel.Secondary,
    tertiary = Panel.Secondary,
    background = Panel.Ground,
    surface = Color(0xFF141414),
    onPrimary = Panel.Ground,
    onBackground = Panel.Ink,
    onSurface = Panel.Ink,
    error = Panel.Signal
)

@Composable
fun KollatzTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        typography = Typography,
        content = content
    )
}
