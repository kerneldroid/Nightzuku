@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.tv.material3.ExperimentalTvMaterial3Api::class
)

package moe.shizuku.manager.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.KeyboardType
import moe.shizuku.manager.ShizukuSettings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import androidx.tv.material3.Text as TvText
import androidx.tv.material3.Surface as TvSurface
import androidx.tv.material3.ClickableSurfaceDefaults as TvClickableSurfaceDefaults
import androidx.wear.compose.material3.AlertDialog as WearAlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults as WearAlertDialogDefaults
import androidx.wear.compose.material3.MaterialTheme as WearMaterialTheme
import androidx.wear.compose.material3.EdgeButton as WearEdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.RadioButton as WearRadioButton
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.Text as WearText
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.SettingsItem
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.TvActionButton
import moe.shizuku.manager.ui.compose.TvDialog
import moe.shizuku.manager.ui.compose.TvSecondaryButton
import moe.shizuku.manager.ui.compose.TvShizukuTheme
import moe.shizuku.manager.ui.compose.WearShizukuTheme
import moe.shizuku.manager.ui.compose.tvFocusBorder
import moe.shizuku.manager.ui.compose.tvFocusScale

internal data class ChoiceOption(
    val title: String,
    val summary: String? = null,
    @param:androidx.annotation.DrawableRes val icon: Int? = null,
    val enabled: Boolean = true
)

@Composable
internal fun PlatformConfirmDialog(
    isWatch: Boolean,
    isTv: Boolean,
    title: String,
    message: String,
    confirmLabel: String,
    dismissLabel: String = stringResource(android.R.string.cancel),
    confirmEnabled: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    if (isWatch) {
        WearShizukuTheme {
            WearAlertDialog(
                visible = true,
                onDismissRequest = onDismiss,
                title = { WearText(title) },
                text = { WearText(message) },
                confirmButton = {
                    WearAlertDialogDefaults.ConfirmButton(
                        onClick = { if (confirmEnabled) onConfirm() }
                    )
                },
                dismissButton = {
                    WearAlertDialogDefaults.DismissButton(onClick = onDismiss)
                }
            )
        }
    } else if (isTv) {
        TvShizukuTheme(wrapSurface = false) {
            val cancelFocusRequester = remember { FocusRequester() }
            TvDialog(
                onDismissRequest = onDismiss,
                title = { TvText(title) },
                initialFocusRequester = cancelFocusRequester,
                text = { TvText(message) },
                confirmButton = {
                    TvActionButton(
                        onClick = onConfirm,
                        enabled = confirmEnabled
                    ) {
                        TvText(confirmLabel)
                    }
                },
                dismissButton = {
                    TvSecondaryButton(
                        onClick = onDismiss,
                        modifier = Modifier.focusRequester(cancelFocusRequester)
                    ) {
                        TvText(dismissLabel)
                    }
                }
            )
        }
    } else {
        ShizukuExpressiveTheme {
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(title) },
                text = { Text(message) },
                confirmButton = {
                    TextButton(
                        enabled = confirmEnabled,
                        onClick = onConfirm
                    ) {
                        Text(confirmLabel)
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) {
                        Text(dismissLabel)
                    }
                },
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.extraLarge
            )
        }
    }
}

@Composable
internal fun WearChoiceDialog(
    title: String,
    choices: List<ChoiceOption>,
    selectedIndex: Int,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit
) {
    androidx.activity.compose.BackHandler(onBack = onDismiss)
    androidx.wear.compose.material3.SwipeToDismissBox(onDismissed = onDismiss) { background ->
        if (background) return@SwipeToDismissBox
        val transformationSpec = rememberTransformationSpec()
        androidx.compose.foundation.layout.Box(
            modifier = Modifier
                .fillMaxSize()
                .background(WearMaterialTheme.colorScheme.background)
        ) {
            moe.shizuku.manager.ui.compose.WearScreenScaffold(
                edgeButton = {
                    WearEdgeButton(
                        onClick = onDismiss,
                        buttonSize = EdgeButtonSize.Small
                    ) {
                        WearText(stringResource(android.R.string.cancel))
                    }
                }
            ) { state, contentPadding ->
                androidx.wear.compose.foundation.lazy.TransformingLazyColumn(
                    state = state,
                    contentPadding = contentPadding,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    item {
                        ListHeader(
                            modifier = Modifier.transformedHeight(this, transformationSpec),
                            transformation = SurfaceTransformation(transformationSpec)
                        ) {
                            WearText(
                                text = title,
                                textAlign = TextAlign.Center,
                                color = WearMaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    for (index in choices.indices) {
                        val choiceTitle = choices[index].title
                        val isSelected = index == selectedIndex
                        item {
                            WearRadioButton(
                                selected = isSelected,
                                enabled = choices[index].enabled,
                                onSelect = { if (choices[index].enabled) onSelect(index) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .transformedHeight(this, transformationSpec),
                                transformation = SurfaceTransformation(transformationSpec),
                                label = { WearText(choiceTitle) },
                                secondaryLabel = choices[index].summary?.let { hint -> { WearText(hint) } }
                            )
                        }
                    }
                }
            }
        }
    }
}


@Composable
internal fun ChoiceDialog(
    title: String,
    choices: List<ChoiceOption>,
    selectedIndex: Int,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
            ) {
                for ((index, choice) in choices.withIndex()) {
                    SettingsItem(
                        index = index,
                        count = choices.size,
                        icon = choice.icon,
                        title = choice.title,
                        summary = choice.summary,
                        showChevron = false,
                        enabled = choice.enabled,
                        onClick = { if (choice.enabled) onSelect(index) },
                        trailing = {
                            RadioButton(
                                selected = index == selectedIndex,
                                enabled = choice.enabled,
                                onClick = { if (choice.enabled) onSelect(index) }
                            )
                        }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        },
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.extraLarge
    )
}

@Composable
internal fun TvChoiceDialog(
    title: String,
    choices: List<ChoiceOption>,
    selectedIndex: Int,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit
) {
    val initialFocusRequester = remember { FocusRequester() }
    val targetIndex = when {
        selectedIndex in choices.indices && choices[selectedIndex].enabled -> selectedIndex
        else -> choices.indexOfFirst { it.enabled }
    }

    TvDialog(
        onDismissRequest = onDismiss,
        title = { TvText(title) },
        initialFocusRequester = initialFocusRequester,
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                for ((index, choice) in choices.withIndex()) {
                    TvChoiceRow(
                        icon = choice.icon,
                        title = choice.title,
                        summary = choice.summary,
                        selected = index == selectedIndex,
                        enabled = choice.enabled,
                        modifier = if (index == targetIndex) {
                            Modifier.focusRequester(initialFocusRequester)
                        } else {
                            Modifier
                        },
                        onClick = { if (choice.enabled) onSelect(index) }
                    )
                }
            }
        },
        confirmButton = {
            TvSecondaryButton(
                onClick = onDismiss,
                modifier = if (targetIndex < 0) {
                    Modifier.focusRequester(initialFocusRequester)
                } else {
                    Modifier
                }
            ) {
                TvText(stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
internal fun TvChoiceRow(
    icon: Int?,
    title: String,
    summary: String?,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val shape = TvMaterialTheme.shapes.medium
    val alpha = if (isSystemInDarkTheme()) 0.35f else 0.14f
    TvSurface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .focusProperties { canFocus = enabled },
        shape = TvClickableSurfaceDefaults.shape(shape = shape),
        scale = tvFocusScale(focusedScale = 1.02f),
        border = tvFocusBorder(shape = shape),
        colors = TvClickableSurfaceDefaults.colors(
            containerColor = if (selected) {
                TvMaterialTheme.colorScheme.primaryContainer.copy(alpha = alpha)
            } else {
                Color.Transparent
            },
            contentColor = TvMaterialTheme.colorScheme.onSurface,
            focusedContainerColor = if (selected) {
                TvMaterialTheme.colorScheme.primaryContainer
            } else {
                TvMaterialTheme.colorScheme.surfaceVariant
            },
            focusedContentColor = if (selected) {
                TvMaterialTheme.colorScheme.onPrimaryContainer
            } else {
                TvMaterialTheme.colorScheme.onSurface
            }
        )
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (icon != null) {
                ShizukuIcon(icon = icon, modifier = Modifier.size(24.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                TvText(text = title, style = TvMaterialTheme.typography.titleMedium)
                if (summary != null) {
                    TvText(
                        text = summary,
                        style = TvMaterialTheme.typography.bodySmall,
                        color = TvMaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (selected) {
                ShizukuIcon(
                    imageVector = Icons.Rounded.Check,
                    modifier = Modifier.size(24.dp),
                    tint = TvMaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
internal fun DevicePortDialog(state: SettingsUiState, watch: Boolean) {
    var input by remember(state.adbTcpPort) { mutableStateOf(state.adbTcpPort.toString()) }
    val port = input.toIntOrNull()?.takeIf {
        it in ShizukuSettings.MIN_ADB_TCP_PORT..ShizukuSettings.MAX_ADB_TCP_PORT
    }
    val dismiss = { state.showAdbTcpPortDialog = false }
    val save = {
        if (port != null) {
            ShizukuSettings.setAdbTcpPort(port)
            state.adbTcpPort = ShizukuSettings.getAdbTcpPort()
            dismiss()
        }
    }
    val title = stringResource(R.string.settings_adb_tcp_port_title)
    val hint = stringResource(R.string.settings_adb_tcp_port_hint)
    val focus = remember { FocusRequester() }
    val field: @Composable () -> Unit = {
        OutlinedTextField(
            value = input,
            onValueChange = { input = it.filter { c -> c in '0'..'9' }.take(5) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.focusRequester(focus),
            isError = port == null,
            supportingText = { Text(hint) }
        )
    }
    if (watch) {
        WearShizukuTheme {
            WearAlertDialog(
                visible = true,
                onDismissRequest = dismiss,
                title = { WearText(title) },
                text = { MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) { field() } },
                confirmButton = {
                    androidx.wear.compose.material3.IconButton(onClick = save, enabled = port != null) {
                        androidx.wear.compose.material3.Icon(Icons.Rounded.Check, stringResource(android.R.string.ok))
                    }
                },
                dismissButton = { WearAlertDialogDefaults.DismissButton(onClick = dismiss) }
            )
        }
    } else {
        TvShizukuTheme(wrapSurface = false) {
            TvDialog(
                onDismissRequest = dismiss,
                initialFocusRequester = focus,
                title = { TvText(title) },
                text = field,
                confirmButton = {
                    TvActionButton(onClick = save, enabled = port != null) { TvText(stringResource(android.R.string.ok)) }
                },
                dismissButton = {
                    TvSecondaryButton(onClick = dismiss) { TvText(stringResource(android.R.string.cancel)) }
                }
            )
        }
    }
}
