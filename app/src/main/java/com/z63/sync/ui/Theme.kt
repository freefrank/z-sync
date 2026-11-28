package com.z63.sync.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Accent = Color(0xFFFFD400)

@Composable
fun ZTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = if (dark) {
        darkColorScheme(
            primary = Accent, onPrimary = Color(0xFF1A1600),
            primaryContainer = Color(0xFF3A3300), onPrimaryContainer = Color(0xFFFFEFA0),
            secondary = Color(0xFFB8C4CF),
            background = Color(0xFF101214), surface = Color(0xFF101214),
            surfaceVariant = Color(0xFF1D2125), surfaceContainer = Color(0xFF181B1E),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF6B5B00), onPrimary = Color.White,
            primaryContainer = Color(0xFFFFE65C), onPrimaryContainer = Color(0xFF211B00),
        )
    }
    MaterialTheme(colorScheme = colors, content = content)
}
