package com.m55.camera.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val ProAmber = Color(0xFFFFC107)
val NightCyan = Color(0xFF4FC3F7)
val ProGreen = Color(0xFF4CAF50)
val ProRed = Color(0xFFEF5350)
val HudSurface = Color(0xCC14161A)
val HudPill = Color(0xB31E2229)

private val CameraDarkColors = darkColorScheme(
    primary = ProAmber,
    onPrimary = Color.Black,
    secondary = NightCyan,
    background = Color.Black,
    surface = Color(0xFF121417),
    onBackground = Color.White,
    onSurface = Color.White,
)

@Composable
fun M55CameraTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CameraDarkColors,
        content = content,
    )
}
