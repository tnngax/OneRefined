package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private val LightColors = lightColorScheme(
    primary = MistPrimaryLight,
    onPrimary = MistOnPrimaryLight,
    primaryContainer = MistPrimaryContainerLight,
    onPrimaryContainer = MistOnPrimaryContainerLight,
    secondary = MistSecondaryLight,
    onSecondary = MistOnSecondaryLight,
    secondaryContainer = MistSecondaryContainerLight,
    onSecondaryContainer = MistOnSecondaryContainerLight,
    tertiary = MistTertiaryLight,
    onTertiary = MistOnTertiaryLight,
    tertiaryContainer = MistTertiaryContainerLight,
    onTertiaryContainer = MistOnTertiaryContainerLight,
    error = MistErrorLight,
    onError = MistOnErrorLight,
    errorContainer = MistErrorContainerLight,
    onErrorContainer = MistOnErrorContainerLight,
    background = MistBackgroundLight,
    onBackground = MistOnBackgroundLight,
    surface = MistSurfaceLight,
    onSurface = MistOnSurfaceLight,
    surfaceVariant = MistSurfaceVariantLight,
    onSurfaceVariant = MistOnSurfaceVariantLight,
    outline = MistOutlineLight,
    outlineVariant = MistOutlineVariantLight,
    surfaceContainerLowest = MistSurfaceContainerLowestLight,
    surfaceContainerLow = MistSurfaceContainerLowLight,
    surfaceContainer = MistSurfaceContainerLight,
    surfaceContainerHigh = MistSurfaceContainerHighLight,
    surfaceContainerHighest = MistSurfaceContainerHighestLight,
)

private val DarkColors = darkColorScheme(
    primary = MistPrimaryDark,
    onPrimary = MistOnPrimaryDark,
    primaryContainer = MistPrimaryContainerDark,
    onPrimaryContainer = MistOnPrimaryContainerDark,
    secondary = MistSecondaryDark,
    onSecondary = MistOnSecondaryDark,
    secondaryContainer = MistSecondaryContainerDark,
    onSecondaryContainer = MistOnSecondaryContainerDark,
    tertiary = MistTertiaryDark,
    onTertiary = MistOnTertiaryDark,
    tertiaryContainer = MistTertiaryContainerDark,
    onTertiaryContainer = MistOnTertiaryContainerDark,
    error = MistErrorDark,
    onError = MistOnErrorDark,
    errorContainer = MistErrorContainerDark,
    onErrorContainer = MistOnErrorContainerDark,
    background = MistBackgroundDark,
    onBackground = MistOnBackgroundDark,
    surface = MistSurfaceDark,
    onSurface = MistOnSurfaceDark,
    surfaceVariant = MistSurfaceVariantDark,
    onSurfaceVariant = MistOnSurfaceVariantDark,
    outline = MistOutlineDark,
    outlineVariant = MistOutlineVariantDark,
    surfaceContainerLowest = MistSurfaceContainerLowestDark,
    surfaceContainerLow = MistSurfaceContainerLowDark,
    surfaceContainer = MistSurfaceContainerDark,
    surfaceContainerHigh = MistSurfaceContainerHighDark,
    surfaceContainerHighest = MistSurfaceContainerHighestDark,
)

val LockBlurShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun LockBlurTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = LockBlurTypography,
        shapes = LockBlurShapes,
        content = content,
    )
}
