package moe.shizuku.manager.starter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.material3.Card as WearCard
import androidx.wear.compose.material3.CardDefaults as WearCardDefaults
import androidx.wear.compose.material3.MaterialTheme as WearMaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text as WearText
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.WearScreenScaffold
import moe.shizuku.manager.ui.compose.WearScreenTitle

@Composable
fun WearStarterScreen(
    output: String,
    failed: Boolean,
    startedWithRoot: Boolean
) {
    val title = stringResource(R.string.starter)
    val bodyText = if (failed) {
        stringResource(R.string.notification_service_start_failed)
    } else {
        stringResource(R.string.notification_service_starting)
    }
    val fallbackText = stringResource(R.string.starting_root_shell)
    val icon = if (startedWithRoot) Icons.Rounded.PlayArrow else Icons.Rounded.Usb
    val transformationSpec = rememberTransformationSpec()

    WearScreenScaffold { state, contentPadding ->
        TransformingLazyColumn(
            state = state,
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item {
                WearScreenTitle(
                    icon = icon,
                    title = title,
                    modifier = Modifier.transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec)
                )
            }
            item {
                WearText(
                    text = bodyText,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                    style = WearMaterialTheme.typography.bodyMedium,
                    color = if (failed) WearMaterialTheme.colorScheme.error
                    else WearMaterialTheme.colorScheme.onSurface
                )
            }
            item {
                WearCard(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    colors = WearCardDefaults.cardColors(
                        containerColor = WearMaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = WearMaterialTheme.colorScheme.onSurface
                    )
                ) {
                    WearText(
                        text = output.ifBlank { fallbackText },
                        style = WearMaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = WearMaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}
