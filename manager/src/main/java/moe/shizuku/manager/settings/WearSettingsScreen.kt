package moe.shizuku.manager.settings

import moe.shizuku.manager.ui.compose.WearDetail
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.WearScreenScaffold
import moe.shizuku.manager.ui.compose.WearScreenTitle

@Composable
internal fun WearSettingsScreen(
    state: SettingsUiState,
    initialPage: DevicePage?,
    language: String,
    night: String,
    openLab: () -> Unit
) {
    var current by rememberSaveable { mutableStateOf(initialPage?.name) }
    val selected = DevicePage.entries.firstOrNull { it.name == current }
    val positions = rememberSaveableStateHolder()
    WearDetail(visible = selected != null, onBack = { current = null }, enabled = !state.isAnyDialogOpen) { detail ->
        val page = selected.takeIf { detail }
        val rows = if (page == null) emptyList() else deviceRows(page, state, language, night)
        val spec = rememberTransformationSpec()
        positions.SaveableStateProvider(page?.name ?: "root") {
            WearScreenScaffold { scroll, padding ->
                TransformingLazyColumn(
                    state = scroll,
                    contentPadding = padding,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    item(key = "heading") {
                        WearScreenTitle(
                            icon = page?.icon ?: R.drawable.ic_action_settings_24dp,
                            title = stringResource(page?.title ?: R.string.settings_title),
                            modifier = Modifier.transformedHeight(this, spec),
                            transformation = SurfaceTransformation(spec)
                        )
                    }
                    if (page == null) {
                        for (section in DevicePage.entries) {
                            item(key = section.name) {
                                FilledTonalButton(
                                    onClick = { current = section.name },
                                    modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
                                    transformation = SurfaceTransformation(spec),
                                    icon = { Icon(painterResource(section.icon), contentDescription = null) },
                                    label = { Text(stringResource(section.title)) }
                                )
                            }
                        }
                        item(key = "lab") {
                            FilledTonalButton(
                                onClick = openLab,
                                modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
                                transformation = SurfaceTransformation(spec),
                                icon = { Icon(painterResource(R.drawable.ic_code_24dp), contentDescription = null) },
                                label = { Text(stringResource(R.string.lab_features_title)) }
                            )
                        }
                    } else {
                        for (row in rows) {
                            item(key = row.id) {
                                val click = row.activate
                                val target = Modifier.fillMaxWidth().transformedHeight(this, spec)
                                val hint: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? =
                                    row.summary?.let { summary -> { Text(summary) } }
                                when {
                                    click == null -> Text(
                                        listOfNotNull(row.title, row.summary).joinToString("\n"),
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center
                                    )
                                    row.checked != null -> SwitchButton(
                                        checked = row.checked,
                                        onCheckedChange = { click() },
                                        modifier = target,
                                        transformation = SurfaceTransformation(spec),
                                        label = { Text(row.title) },
                                        secondaryLabel = hint
                                    )
                                    else -> FilledTonalButton(
                                        onClick = click,
                                        modifier = target,
                                        transformation = SurfaceTransformation(spec),
                                        label = { Text(row.title) },
                                        secondaryLabel = hint
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
