package com.live.lang.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

@Composable
internal actual fun SystemAppearance(isDark: Boolean) {
    if (isDark) DarkColorScheme else LightColorScheme
}