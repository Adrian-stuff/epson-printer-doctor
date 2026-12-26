package com.epsonprinterdoctor.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val EpsonBlue = Color(0xFF0F4C81)
val EpsonCyan = Color(0xFF00A9E0)
val EpsonMagenta = Color(0xFFD6248A)
val EpsonYellow = Color(0xFFF5C400)
val StatusGreen = Color(0xFF1E8449)
val StatusOrange = Color(0xFFE67E22)
val StatusRed = Color(0xFFC0392B)

private val LightColors = lightColorScheme(
    primary = EpsonBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E6F5),
    onPrimaryContainer = Color(0xFF082847),
    secondary = Color(0xFF2E6F95),
    onSecondary = Color.White,
    background = Color(0xFFF6F8FB),
    surface = Color.White,
    surfaceVariant = Color(0xFFE9EEF4),
    error = StatusRed
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF6CB4EE),
    onPrimary = Color(0xFF002642),
    primaryContainer = Color(0xFF143C61),
    onPrimaryContainer = Color(0xFFD6E6F5),
    secondary = Color(0xFF6CC8E8),
    onSecondary = Color(0xFF002E3D),
    background = Color(0xFF101418),
    surface = Color(0xFF171D24),
    surfaceVariant = Color(0xFF232C36),
    error = Color(0xFFFF7A6B)
)

@Composable
fun EpsonDoctorTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}
