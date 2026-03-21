package com.openclaw.androidchat.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val LightColors = lightColorScheme(
    primary = Blue600,
    onPrimary = Gray50,
    secondary = Blue800,
    onSecondary = Gray50,
    surface = Gray50,
    primaryContainer = Blue50
)

private val DarkColors = darkColorScheme(
    primary = Blue600,
    secondary = Blue800
)

@Composable
fun OpenClawChatTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = Typography,
        content = content
    )
}
