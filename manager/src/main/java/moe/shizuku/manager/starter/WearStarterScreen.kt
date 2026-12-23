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
import androidx.wear.compose.material3.FilledTonalButton
import androidx.compose.runtime.remember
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
    onCopyLog: () -> Unit,
    failed: Boolean,
    startedWithRoot: Boolean
) {
    val title = stringResource(if (startedWithRoot) R.string.starter_mode_root_badge else R.string.starter_mode_adb_badge)
    val bodyText = if (failed) {
        stringResource(R.string.notification_service_start_failed)
    } else {
        stringResource(R.string.notification_service_starting)
    }
    val lines = remember(output) { output.lineSequence().filter { it.isNotBlank() }.toList() }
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
            if (lines.isNotEmpty()) {
                item(key = "copy") {
                    FilledTonalButton(
                        onClick = onCopyLog,
                        modifier = Modifier.fillMaxWidth().transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec),
                        label = { WearText(stringResource(R.string.starter_copy_log)) }
                    )
                }
                items(lines.size) { index ->
                    WearText(
                        text = lines[index],
                        modifier = Modifier.fillMaxWidth(),
                        style = WearMaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = WearMaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
