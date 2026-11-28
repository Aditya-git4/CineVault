package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val CineVaultDarkColorScheme = darkColorScheme(
    primary = CinemaCrimson,
    onPrimary = CinemaAlabaster,
    primaryContainer = CinemaCrimsonContainer,
    onPrimaryContainer = CinemaOnCrimsonContainer,
    secondary = CinemaAmberGold,
    onSecondary = CinemaObsidian,
    secondaryContainer = CinemaAmberContainer,
    onSecondaryContainer = CinemaOnAmberContainer,
    tertiary = CinemaSuccessGreen,
    onTertiary = CinemaObsidian,
    background = CinemaObsidian,
    onBackground = CinemaAlabaster,
    surface = CinemaCharcoal,
    onSurface = CinemaAlabaster,
    surfaceVariant = CinemaSurfaceElevated,
    onSurfaceVariant = CinemaSlateMuted,
    surfaceContainerLowest = CinemaObsidian,
    surfaceContainerLow = CinemaCharcoal,
    surfaceContainer = CinemaSurface,
    surfaceContainerHigh = CinemaSurfaceElevated,
    surfaceContainerHighest = CinemaSurfaceHighest,
    outline = CinemaOutline,
    outlineVariant = CinemaOutlineSubtle,
    error = CinemaErrorCoral,
    onError = CinemaAlabaster,
    errorContainer = CinemaErrorContainer,
    onErrorContainer = CinemaOnCrimsonContainer
)

val CineVaultShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun CineVaultTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = CineVaultDarkColorScheme,
        typography = CineVaultTypography,
        shapes = CineVaultShapes,
        content = content
    )
}
