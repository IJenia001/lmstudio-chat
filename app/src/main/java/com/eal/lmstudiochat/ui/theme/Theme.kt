package com.eal.lmstudiochat.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.eal.lmstudiochat.data.ThemeMode

private val Accent = Color(0xFFC6E07A)
private val Ink = Color(0xFF10120F)
private val Panel = Color(0xFF1A1D18)
private val PanelHigh = Color(0xFF262A22)
private val InkText = Color(0xFFE7EADF)
private val DarkMuted = Color(0xFF9AA392)
private val DarkDanger = Color(0xFFE08A78)

private val LightAccent = Color(0xFF3E5C22)
private val Paper = Color(0xFFF4F6EF)
private val LightPanel = Color(0xFFFFFFFF)
private val LightPanelHigh = Color(0xFFE7EBDF)
private val LightText = Color(0xFF1A1E16)
private val LightMuted = Color(0xFF5C6554)
private val LightDanger = Color(0xFFB94B3A)

data class ChatPalette(
    val userBubble: Color,
    val assistantBubble: Color,
    val muted: Color,
    val danger: Color,
    val codeBackground: Color,
    val tableHeader: Color,
)

private val DarkPalette = ChatPalette(
    userBubble = Color(0xFF3C4C30),
    assistantBubble = Color(0xFF22261E),
    muted = DarkMuted,
    danger = DarkDanger,
    codeBackground = Color(0xFF161914),
    tableHeader = Color(0xFF22261E),
)

private val LightPalette = ChatPalette(
    userBubble = Color(0xFFD7E8C4),
    assistantBubble = Color(0xFFEEF2E6),
    muted = LightMuted,
    danger = LightDanger,
    codeBackground = Color(0xFFE4E9DA),
    tableHeader = Color(0xFFD5DCC8),
)

val LocalChatPalette = staticCompositionLocalOf { DarkPalette }

private val DarkColors = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF17200A),
    secondary = Accent,
    background = Ink,
    onBackground = InkText,
    surface = Panel,
    onSurface = InkText,
    surfaceVariant = PanelHigh,
    onSurfaceVariant = DarkMuted,
    error = DarkDanger,
    outline = Color(0xFF3A4034),
)

private val LightColors = lightColorScheme(
    primary = LightAccent,
    onPrimary = Color(0xFFF7FAF1),
    secondary = LightAccent,
    background = Paper,
    onBackground = LightText,
    surface = LightPanel,
    onSurface = LightText,
    surfaceVariant = LightPanelHigh,
    onSurfaceVariant = LightMuted,
    error = LightDanger,
    outline = Color(0xFFC5CDB8),
)

@Composable
fun LmTheme(
    mode: ThemeMode = ThemeMode.System,
    content: @Composable () -> Unit,
) {
    val dark = when (mode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
            window.decorView.setBackgroundColor(if (dark) 0xFF10120F.toInt() else 0xFFF4F6EF.toInt())
        }
    }
    CompositionLocalProvider(LocalChatPalette provides if (dark) DarkPalette else LightPalette) {
        MaterialTheme(
            colorScheme = if (dark) DarkColors else LightColors,
            content = content,
        )
    }
}
