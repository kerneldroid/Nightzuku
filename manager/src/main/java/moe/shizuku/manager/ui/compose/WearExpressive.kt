package moe.shizuku.manager.ui.compose

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.ColorScheme as WearColorScheme
import androidx.wear.compose.material3.Icon as WearIcon
import androidx.wear.compose.material3.LocalContentColor as WearLocalContentColor
import androidx.wear.compose.material3.MaterialTheme as WearMaterialTheme
import androidx.wear.compose.material3.ScreenScaffold as WearScaffold
import androidx.wear.compose.material3.Text as WearText
import androidx.wear.compose.material3.TimeText as WearTimeText
import androidx.wear.compose.material3.dynamicColorScheme as WearDynamicColorScheme
import moe.shizuku.manager.app.ThemeHelper

@Composable
fun WearShizukuTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()

    val fallbackColorScheme = WearColorScheme()

    val colorScheme = if (ThemeHelper.isUsingSystemColor() && Build.VERSION.SDK_INT >= 31) {
        WearDynamicColorScheme(context) ?: fallbackColorScheme
    } else {
        fallbackColorScheme
    }

    val finalColorScheme = if (dark && ThemeHelper.isBlackNightTheme(context)) {
        colorScheme.copy(
            background = Color.Black,
            onBackground = Color.White,
            surfaceContainerLow = Color.Black,
            surfaceContainer = Color(0xFF0B0B0B),
            surfaceContainerHigh = Color(0xFF141414),
            onSurface = Color.White,
            onSurfaceVariant = Color(0xFFE0E0E0),
            outline = Color(0xFF999999),
            onPrimary = Color.Black,
            onSecondary = Color.Black
        )
    } else {
        colorScheme
    }

    WearMaterialTheme(
        colorScheme = finalColorScheme
    ) {
        CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides finalColorScheme.onSurface,
            WearLocalContentColor provides finalColorScheme.onSurface,
            content = content
        )
    }
}

@Composable
fun WearScreenScaffold(
    edgeButton: (@Composable BoxScope.() -> Unit)? = null,
    content: @Composable (
        state: androidx.wear.compose.foundation.lazy.TransformingLazyColumnState,
        contentPadding: PaddingValues
    ) -> Unit
) {
    val state = androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState()
    androidx.wear.compose.material3.AppScaffold(
        timeText = { WearTimeText() }
    ) {
        if (edgeButton != null) {
            WearScaffold(
                scrollState = state,
                edgeButton = edgeButton
            ) { contentPadding ->
                content(state, contentPadding)
            }
        } else {
            WearScaffold(
                scrollState = state
            ) { contentPadding ->
                content(state, contentPadding)
            }
        }
    }
}

@Composable
fun WearScreenTitle(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    transformation: androidx.wear.compose.material3.SurfaceTransformation? = null
) {
    androidx.wear.compose.material3.ListHeader(
        modifier = modifier,
        transformation = transformation
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            WearIcon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = WearMaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(6.dp))
            WearText(
                text = title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                color = WearMaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
fun WearScreenTitle(
    @androidx.annotation.DrawableRes icon: Int,
    title: String,
    modifier: Modifier = Modifier,
    iconSize: androidx.compose.ui.unit.Dp = 18.dp,
    transformation: androidx.wear.compose.material3.SurfaceTransformation? = null
) {
    androidx.wear.compose.material3.ListHeader(
        modifier = modifier,
        transformation = transformation
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape),
                contentAlignment = Alignment.Center
            ) {
                WearIcon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    modifier = Modifier.requiredSize(iconSize),
                    tint = WearMaterialTheme.colorScheme.primary
                )
            }
            Spacer(Modifier.width(6.dp))
            WearText(
                text = title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                color = WearMaterialTheme.colorScheme.primary
            )
        }
    }
}

/** Keep the root gesture free for the activity. Both rotary back and swipe pop one level. */
@Composable
internal fun WearDetail(
    visible: Boolean,
    onBack: () -> Unit,
    enabled: Boolean = true,
    content: @Composable (detail: Boolean) -> Unit
) {
    if (!visible) {
        content(false)
        return
    }
    androidx.activity.compose.BackHandler(enabled = enabled, onBack = onBack)
    androidx.wear.compose.material3.SwipeToDismissBox(
        onDismissed = onBack,
        userSwipeEnabled = enabled
    ) { background ->
        content(!background)
    }
}
