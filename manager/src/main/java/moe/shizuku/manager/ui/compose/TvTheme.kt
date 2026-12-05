package moe.shizuku.manager.ui.compose

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.tv.material3.ColorScheme as TvColorScheme
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import moe.shizuku.manager.app.ThemeHelper

@OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)
@Composable
fun TvShizukuTheme(
    wrapSurface: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()

    val useDynamic = ThemeHelper.isUsingSystemColor() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    val baseScheme = when {
        useDynamic && dark -> dynamicDarkColorScheme(context)
        useDynamic -> dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }

    var colorScheme = TvColorScheme(
        primary = baseScheme.primary,
        onPrimary = baseScheme.onPrimary,
        primaryContainer = baseScheme.primaryContainer,
        onPrimaryContainer = baseScheme.onPrimaryContainer,
        secondary = baseScheme.secondary,
        onSecondary = baseScheme.onSecondary,
        secondaryContainer = baseScheme.secondaryContainer,
        onSecondaryContainer = baseScheme.onSecondaryContainer,
        tertiary = baseScheme.tertiary,
        onTertiary = baseScheme.onTertiary,
        tertiaryContainer = baseScheme.tertiaryContainer,
        onTertiaryContainer = baseScheme.onTertiaryContainer,
        background = baseScheme.background,
        onBackground = baseScheme.onBackground,
        surface = baseScheme.surface,
        onSurface = baseScheme.onSurface,
        surfaceVariant = baseScheme.surfaceVariant,
        onSurfaceVariant = baseScheme.onSurfaceVariant,
        error = baseScheme.error,
        onError = baseScheme.onError,
        errorContainer = baseScheme.errorContainer,
        onErrorContainer = baseScheme.onErrorContainer,
        border = baseScheme.outline,
        borderVariant = baseScheme.outlineVariant,
        scrim = baseScheme.scrim,
        inverseSurface = baseScheme.inverseSurface,
        inverseOnSurface = baseScheme.inverseOnSurface,
        inversePrimary = baseScheme.inversePrimary,
        surfaceTint = baseScheme.surfaceTint
    )

    var phoneColorScheme = baseScheme
    if (dark && ThemeHelper.isBlackNightTheme(context)) {
        colorScheme = colorScheme.copy(
            background = Color.Black,
            surface = Color.Black,
            surfaceVariant = Color(0xFF1A1A1A),
            border = baseScheme.outline,
            borderVariant = Color(0xFF3A3A3A)
        )
        phoneColorScheme = baseScheme.copy(
            background = Color.Black,
            surface = Color.Black,
            surfaceVariant = Color(0xFF1A1A1A),
            surfaceContainer = Color(0xFF121212),
            surfaceContainerLow = Color(0xFF0A0A0A),
            surfaceContainerLowest = Color.Black,
            surfaceContainerHigh = Color(0xFF1A1A1A),
            surfaceContainerHighest = Color(0xFF242424)
        )
    }

    TvMaterialTheme(
        colorScheme = colorScheme
    ) {
        androidx.compose.material3.MaterialTheme(
            colorScheme = phoneColorScheme
        ) {
            if (wrapSurface) {
                androidx.tv.material3.Surface(
                    modifier = Modifier.fillMaxSize(),
                    colors = androidx.tv.material3.SurfaceDefaults.colors(
                        containerColor = colorScheme.background,
                        contentColor = colorScheme.onSurface
                    )
                ) {
                    CompositionLocalProvider(
                        androidx.compose.material3.LocalContentColor provides colorScheme.onSurface,
                        androidx.tv.material3.LocalContentColor provides colorScheme.onSurface,
                        content = content
                    )
                }
            } else {
                CompositionLocalProvider(
                    androidx.compose.material3.LocalContentColor provides colorScheme.onSurface,
                    androidx.tv.material3.LocalContentColor provides colorScheme.onSurface,
                    content = content
                )
            }
        }
    }
}
